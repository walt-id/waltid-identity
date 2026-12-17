@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile.swiftinterop

import id.walt.wallet2.mobile.MobileWalletPresentationErrorCode
import id.walt.wallet2.mobile.toMobileErrorCode
import id.waltid.openid4vp.wallet.UnsafePresentationErrorResponseException
import id.walt.wallet2.consent.PaymentConsentException
import id.walt.wallet2.consent.PaymentConsentFailure
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.toRegistrationTrust
import id.walt.registration.RegistrationCertificateTrustSettings
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.handlers.PreviewSessionException
import id.walt.wallet2.mobile.MobileWalletConfig
import id.walt.wallet2.mobile.MobileWalletCrossProcessAccess
import id.walt.wallet2.mobile.MobileWalletDatabaseKey
import id.walt.wallet2.mobile.MobileWalletKeyType
import id.walt.wallet2.mobile.MobileWalletPersistence
import id.walt.wallet2.mobile.MobileWalletTransactionDataProfile
import id.walt.wallet2.mobile.WalletAttestationConfig
import id.walt.wallet2.mobile.WalletProviderConfig
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import id.waltid.openid4vci.wallet.metadata.MetadataSigner
import id.waltid.openid4vci.wallet.metadata.MetadataSignerTrustType
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationFailure
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.persistence.keys.KeyUseAuthorizationPrompt
import id.walt.crypto2.keys.KeyUseAuthorizationReuseEnforcement
import id.walt.crypto2.keys.KeyUseAuthorizationReuseTimeoutValidation
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.crypto2.keys.KeyUseAuthorizationUnsupportedReason
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.time.Instant
import id.walt.wallet2.status.CredentialStatusReviewChangedException

/**
 * Configuration used when creating an iOS [WalletSdkBridge].
 *
 * @property walletId Stable wallet identifier used for database naming and persisted wallet state.
 * @property persistence Wallet-local persistence configuration.
 * @property databaseKeyProvider Swift-owned database key provider used when [persistence] uses
 * [WalletBridgeDatabaseKeyConfiguration.Provided].
 * @property attestation Optional client-attestation configuration for issuers that require it.
 * @property issuerMetadataTrustResolver Optional Swift-owned verifier for signed Credential Issuer Metadata.
 * @property preferredLocales Ordered BCP 47 locale preferences used to select display metadata.
 * @property transactionDataProfiles Transaction data profiles this wallet accepts.
 * @property clientIdTrustConfiguration Trust anchors used to authenticate verifier Request Objects.
 * @property appGroupIdentifier Shared container used by the app and document-provider extension.
 * @property keychainAccessGroup Shared Keychain access group used for database and signing keys.
 * @property defaultKeyUseAuthorizationPolicy Default authorization policy for newly created wallet keys.
 * @property keyUseAuthorizationPrompt Prompt text used for protected signing operations.
 */
public data class WalletBridgeConfiguration(
    public val walletId: String = "default",
    public val persistence: WalletBridgePersistence = WalletBridgePersistence(),
    public val databaseKeyProvider: WalletBridgeDatabaseEncryptionKeyProvider? = null,
    public val attestation: WalletAttestationConfig? = null,
    /** Enterprise Wallet Provider. When set, it supplies WIA and is the fallback KA provider. */
    public val walletProvider: WalletProviderConfig? = null,
    /** Signed metadata is neither requested nor accepted when this trust resolver is absent. */
    public val issuerMetadataTrustResolver: WalletBridgeIssuerMetadataTrustResolver? = null,
    public val preferredLocales: List<String> = emptyList(),
    public val transactionDataProfiles: List<MobileWalletTransactionDataProfile> = emptyList(),
    /** Independently configured payment attestation issuer keys. */
    public val paymentCredentialIssuers: List<WalletBridgePaymentCredentialIssuer> = emptyList(),
    public val clientIdTrustConfiguration: WalletBridgeClientIdTrustConfiguration = WalletBridgeClientIdTrustConfiguration(),
    public val appGroupIdentifier: String? = null,
    public val keychainAccessGroup: String? = null,
    public val defaultKeyUseAuthorizationPolicy: WalletBridgeKeyUseAuthorizationPolicy =
        WalletBridgeKeyUseAuthorizationPolicy.BiometricCurrentSet,
    public val keyUseAuthorizationPrompt: KeyUseAuthorizationPrompt = KeyUseAuthorizationPrompt(),
    /** Shared identity policy and trusted, explicitly registered recovery providers. */
    public val signingIdentity: id.walt.wallet2.mobile.identity.SigningIdentityConfiguration = id.walt.wallet2.mobile.identity.SigningIdentityConfiguration(),
)

/**
 * Swift-bridge representation of the authorization policy selected for a newly created key.
 *
 * @property type Selected authorization-policy variant.
 * @property timeoutSeconds Fixed timed-reuse interval in seconds, only for [WalletBridgeKeyUseAuthorizationPolicyType.BiometricTimedReuse].
 */
@Serializable
public data class WalletBridgeKeyUseAuthorizationPolicy(
    public val type: WalletBridgeKeyUseAuthorizationPolicyType,
    public val timeoutSeconds: Int? = null,
) {
    init {
        when (type) {
            WalletBridgeKeyUseAuthorizationPolicyType.BiometricTimedReuse ->
                require(timeoutSeconds != null && timeoutSeconds in 1..30) {
                    "Timed biometric reuse timeout must be between 1 and 30 seconds"
                }

            WalletBridgeKeyUseAuthorizationPolicyType.DeviceCredential,
            WalletBridgeKeyUseAuthorizationPolicyType.BiometricOrDeviceCredential -> require(timeoutSeconds != null && timeoutSeconds in 0..30)
            WalletBridgeKeyUseAuthorizationPolicyType.BiometricAny,
            WalletBridgeKeyUseAuthorizationPolicyType.None,
            WalletBridgeKeyUseAuthorizationPolicyType.BiometricCurrentSet ->
                require(timeoutSeconds == null) { "Only timed biometric reuse accepts a timeout" }
        }
    }

    /** Predefined bridge policies that do not require a timeout. */
    public companion object {
        /** Ordinary non-interactive private-key operations. */
        public val None: WalletBridgeKeyUseAuthorizationPolicy =
            WalletBridgeKeyUseAuthorizationPolicy(WalletBridgeKeyUseAuthorizationPolicyType.None)
        /** Strong biometric authentication for every private-key operation. */
        public val BiometricCurrentSet: WalletBridgeKeyUseAuthorizationPolicy =
            WalletBridgeKeyUseAuthorizationPolicy(WalletBridgeKeyUseAuthorizationPolicyType.BiometricCurrentSet)
    }
}

/** Variants supported by [WalletBridgeKeyUseAuthorizationPolicy]. */
@Serializable
public enum class WalletBridgeKeyUseAuthorizationPolicyType {
    None,
    BiometricCurrentSet,
    BiometricTimedReuse,
    BiometricAny,
    DeviceCredential,
    BiometricOrDeviceCredential,
}

internal fun WalletBridgeKeyUseAuthorizationPolicy.toCorePolicy(): KeyUseAuthorizationPolicy = when (type) {
    WalletBridgeKeyUseAuthorizationPolicyType.BiometricAny -> KeyUseAuthorizationPolicy.BiometricAny
    WalletBridgeKeyUseAuthorizationPolicyType.DeviceCredential -> KeyUseAuthorizationPolicy.DeviceCredential(requireNotNull(timeoutSeconds))
    WalletBridgeKeyUseAuthorizationPolicyType.BiometricOrDeviceCredential -> KeyUseAuthorizationPolicy.BiometricOrDeviceCredential(requireNotNull(timeoutSeconds))
    WalletBridgeKeyUseAuthorizationPolicyType.None -> KeyUseAuthorizationPolicy.None
    WalletBridgeKeyUseAuthorizationPolicyType.BiometricCurrentSet -> KeyUseAuthorizationPolicy.BiometricCurrentSet
    WalletBridgeKeyUseAuthorizationPolicyType.BiometricTimedReuse ->
        KeyUseAuthorizationPolicy.BiometricTimedReuse(requireNotNull(timeoutSeconds))
}

internal fun KeyUseAuthorizationPolicy.toBridgePolicy(): WalletBridgeKeyUseAuthorizationPolicy = when (this) {
    KeyUseAuthorizationPolicy.BiometricAny -> WalletBridgeKeyUseAuthorizationPolicy(WalletBridgeKeyUseAuthorizationPolicyType.BiometricAny)
    is KeyUseAuthorizationPolicy.DeviceCredential -> WalletBridgeKeyUseAuthorizationPolicy(WalletBridgeKeyUseAuthorizationPolicyType.DeviceCredential, timeoutSeconds)
    is KeyUseAuthorizationPolicy.BiometricOrDeviceCredential -> WalletBridgeKeyUseAuthorizationPolicy(WalletBridgeKeyUseAuthorizationPolicyType.BiometricOrDeviceCredential, timeoutSeconds)
    KeyUseAuthorizationPolicy.None -> WalletBridgeKeyUseAuthorizationPolicy.None
    KeyUseAuthorizationPolicy.BiometricCurrentSet -> WalletBridgeKeyUseAuthorizationPolicy.BiometricCurrentSet
    is KeyUseAuthorizationPolicy.BiometricTimedReuse -> WalletBridgeKeyUseAuthorizationPolicy(
        type = WalletBridgeKeyUseAuthorizationPolicyType.BiometricTimedReuse,
        timeoutSeconds = timeoutSeconds,
    )
}

/** Swift-friendly result of a key-use authorization preflight. */
@ConsistentCopyVisibility
@Serializable
public data class WalletBridgeKeyPreflight internal constructor(
    /** Whether the requested authorization policy is supported with the reported metadata. */
    public val supported: Boolean,
    /** The authorization policy that will be effective when [supported] is true. */
    public val effectivePolicy: WalletBridgeKeyUseAuthorizationPolicy? = null,
    /** The enforcement boundary for timed reuse, when a timed policy is supported. */
    public val reuseEnforcement: WalletBridgeKeyUseAuthorizationReuseEnforcement? = null,
    /** How a timed-reuse interval can be validated after key creation or restoration. */
    public val timeoutValidation: WalletBridgeKeyUseAuthorizationReuseTimeoutValidation? = null,
    /** Core preflight reason when the request is unsupported. */
    public val failure: KeyUseAuthorizationUnsupportedReason? = null,
) {
    init {
        require(supported == (failure == null) && supported == (effectivePolicy != null)) {
            "Wallet bridge preflight must include an effective policy exactly when supported"
        }
        val timed = (effectivePolicy?.timeoutSeconds ?: 0) > 0
        require((reuseEnforcement != null) == timed && (timeoutValidation != null) == timed) {
            "Timed bridge preflight must include enforcement and timeout validation only for timed policy"
        }
    }
}

internal fun KeyUseAuthorizationSupport.toBridgeModel(): WalletBridgeKeyPreflight = when (this) {
    is KeyUseAuthorizationSupport.Supported -> WalletBridgeKeyPreflight(
        supported = true,
        effectivePolicy = effectivePolicy.toBridgePolicy(),
        reuseEnforcement = reuseEnforcement?.toBridgeModel(),
        timeoutValidation = timeoutValidation?.toBridgeModel(),
    )
    is KeyUseAuthorizationSupport.Unsupported -> WalletBridgeKeyPreflight(supported = false, failure = reason)
}

/** Enforcement boundary reported for a supported timed-reuse key. */
@Serializable
public enum class WalletBridgeKeyUseAuthorizationReuseEnforcement {
    PlatformKeyStore,
    ProviderProcess,
}

/** Timeout-validation capability reported for a supported timed-reuse key. */
@Serializable
public enum class WalletBridgeKeyUseAuthorizationReuseTimeoutValidation {
    IndependentReadback,
    ProviderConfigurationOnly,
}

internal fun KeyUseAuthorizationReuseEnforcement.toBridgeModel(): WalletBridgeKeyUseAuthorizationReuseEnforcement = when (this) {
    KeyUseAuthorizationReuseEnforcement.PlatformKeyStore ->
        WalletBridgeKeyUseAuthorizationReuseEnforcement.PlatformKeyStore
    KeyUseAuthorizationReuseEnforcement.ProviderProcess ->
        WalletBridgeKeyUseAuthorizationReuseEnforcement.ProviderProcess
}

internal fun KeyUseAuthorizationReuseTimeoutValidation.toBridgeModel():
    WalletBridgeKeyUseAuthorizationReuseTimeoutValidation = when (this) {
    KeyUseAuthorizationReuseTimeoutValidation.IndependentReadback ->
        WalletBridgeKeyUseAuthorizationReuseTimeoutValidation.IndependentReadback
    KeyUseAuthorizationReuseTimeoutValidation.ProviderConfigurationOnly ->
        WalletBridgeKeyUseAuthorizationReuseTimeoutValidation.ProviderConfigurationOnly
}

/**
 * Verifier Request Object trust configuration exposed to the Swift wallet bridge.
 *
 * @property x509TrustAnchorsPem PEM-encoded trust anchors pinned by the hosting application.
 *   Required for OpenID4VP `x509_san_dns` and `x509_hash` clients; an empty list fails those
 *   prefixes closed. Append additional PEMs to trust more verifiers.
 * @property preRegisteredClientMetadataJson Explicit pre-registered client metadata, keyed by client ID.
 * @property registrationTrustAnchorsPem Registrar PEM certificates, separate from access-certificate trust.
 * @property registrationSubjects Authenticated client IDs mapped to registered semantic identifiers.
 * @property registrationStatusSignerCertificates Exact status-list URLs mapped to explicitly trusted signer PEMs.
 */
public data class WalletBridgeClientIdTrustConfiguration(
    public val x509TrustAnchorsPem: List<String> = emptyList(),
    public val preRegisteredClientMetadataJson: Map<String, String> = emptyMap(),
    public val registrationTrustAnchorsPem: List<String> = emptyList(),
    public val registrationSubjects: Map<String, String> = emptyMap(),
    public val registrationStatusSignerCertificates: Map<String, String> = emptyMap(),
)

internal fun WalletBridgeClientIdTrustConfiguration.toClientIdTrustConfiguration(): ClientIdTrustConfiguration =
    ClientIdTrustConfiguration(
        x509TrustAnchors = InMemoryTrustStore(x509TrustAnchorsPem.map(X509CertificateUtil::parseCertificatePem)),
        preRegisteredClients = preRegisteredClientMetadataJson.mapValues { (clientId, metadataJson) ->
            ClientMetadata.fromJson(metadataJson).getOrElse { cause ->
                throw IllegalArgumentException("Malformed pre-registered client metadata for '$clientId'", cause)
            }
        },
        registrationCertificates = registrationTrustAnchorsPem.takeIf { it.isNotEmpty() }?.let {
            RegistrationCertificateTrustSettings(it, registrationSubjects, registrationStatusSignerCertificates).toRegistrationTrust()
        },
    )

internal fun WalletBridgeConfiguration.toMobileWalletConfig(): MobileWalletConfig {
    require((appGroupIdentifier == null) == (keychainAccessGroup == null)) {
        "App Group and Keychain access group must be configured together"
    }
    return MobileWalletConfig(
        walletId = walletId,
        attestationConfig = attestation,
        walletProvider = walletProvider,
        credentialIssuerMetadataTrustResolver = issuerMetadataTrustResolver?.let { bridgeResolver ->
            CredentialIssuerMetadataTrustResolver { compactJwt, expectedCredentialIssuer ->
                bridgeResolver.verify(compactJwt, expectedCredentialIssuer).toMetadataSigner()
            }
        },
        persistence = persistence.toMobileWalletPersistence(databaseKeyProvider),
        preferredLocales = preferredLocales,
        transactionDataProfiles = transactionDataProfiles,
        paymentCredentialIssuers = paymentCredentialIssuers.map { it.toCore() },
        defaultKeyUseAuthorizationPolicy = defaultKeyUseAuthorizationPolicy.toCorePolicy(),
        keyUseAuthorizationPrompt = keyUseAuthorizationPrompt,
        signingIdentity = signingIdentity,
        crossProcessAccess = appGroupIdentifier?.let { appGroup ->
            MobileWalletCrossProcessAccess(
                appGroupIdentifier = appGroup,
                keychainAccessGroup = requireNotNull(keychainAccessGroup),
            )
        },
    )
}

/** Trusted signer details returned after Swift verifies signed Credential Issuer Metadata. */
public data class WalletBridgeIssuerMetadataSigner(
    /** Identifier of the trusted verification key, as reported by the trust resolver. */
    public val keyId: String?,
    /** JWS algorithm verified by the trust resolver. */
    public val algorithm: String,
    /** Authority category established by the trust resolver. */
    public val trustType: WalletBridgeIssuerMetadataSignerTrustType,
)

/** Authority category assigned by Swift after it verifies the signed metadata JWS. */
public enum class WalletBridgeIssuerMetadataSignerTrustType {
    /** The signer is the trusted credential issuer. */
    TrustedIssuer,
    /** The signer is a trusted delegate of the credential issuer. */
    TrustedDelegate,
}

/**
 * Swift-facing trust boundary for signed Credential Issuer Metadata.
 *
 * Implementations must verify the JWS and establish that its signer is authorized for the requested issuer.
 * Returning normally authorizes the metadata for wallet use.
 */
public interface WalletBridgeIssuerMetadataTrustResolver {
    /**
     * @param compactJwt Compact JWS returned by the Credential Issuer Metadata endpoint.
     * @param expectedCredentialIssuer Credential issuer for which signer authority must be established.
     * @return Trusted signer details used to retain metadata provenance.
     */
    public suspend fun verify(
        compactJwt: String,
        expectedCredentialIssuer: String,
    ): WalletBridgeIssuerMetadataSigner
}

private fun WalletBridgeIssuerMetadataSigner.toMetadataSigner(): MetadataSigner = MetadataSigner(
    keyId = keyId,
    algorithm = algorithm,
    trustType = when (trustType) {
        WalletBridgeIssuerMetadataSignerTrustType.TrustedIssuer -> MetadataSignerTrustType.TRUSTED_ISSUER
        WalletBridgeIssuerMetadataSignerTrustType.TrustedDelegate -> MetadataSignerTrustType.TRUSTED_DELEGATE
    },
)

/**
 * Persistence configuration exposed to the Swift wallet bridge.
 *
 * @property databaseKey Owner of the encrypted local database key.
 * @property credentialStore Optional credential-store override exposed by the Swift facade.
 * @property didStore Optional DID-store override exposed by the Swift facade.
 */
public data class WalletBridgePersistence(
    public val databaseKey: WalletBridgeDatabaseKeyConfiguration = WalletBridgeDatabaseKeyConfiguration.Managed,
    public val credentialStore: WalletBridgeCredentialStore? = null,
    public val didStore: WalletBridgeDidStore? = null,
)

/**
 * Database-key ownership modes exposed to the Swift wallet bridge.
 */
public enum class WalletBridgeDatabaseKeyConfiguration {
    /** Platform-managed encrypted database key. */
    Managed,

    /** Encrypted database key supplied by Swift app code. */
    Provided,
}

/**
 * Database key material returned by a Swift-owned database key provider.
 *
 * @property keyId Stable identifier for the database key.
 * @property material Raw SQLCipher key material.
 */
public data class WalletBridgeDatabaseEncryptionKey(
    public val keyId: String,
    public val material: ByteArray,
)

/**
 * Swift-facing provider for app-supplied encrypted wallet database keys.
 */
public interface WalletBridgeDatabaseEncryptionKeyProvider {
    /**
     * Returns the existing encryption key for [databaseName] or creates one if this provider owns creation.
     */
    public suspend fun getOrCreateKey(walletId: String, databaseName: String): WalletBridgeDatabaseEncryptionKey

    /**
     * Deletes provider-owned key material for [databaseName], if present.
     */
    public suspend fun deleteKey(walletId: String, databaseName: String)
}

/**
 * Credential entry exchanged with Swift custom credential stores.
 *
 * @property id Stable wallet-local credential identifier.
 * @property serializedCredential Raw serialized credential value.
 * @property format Credential format, for example `vc+sd-jwt` or `jwt_vc_json`.
 * @property label Optional user-facing credential label.
 * @property addedAt Optional ISO-8601 timestamp for when the credential was added.
 * @property metadataJson Optional arbitrary metadata as a JSON string.
 */
public data class WalletBridgeStoredCredential(
    public val id: String,
    public val serializedCredential: String,
    public val format: String,
    public val label: String? = null,
    public val addedAt: String? = null,
    public val metadataJson: String? = null,
)

/**
 * Swift-facing credential store override.
 */
public interface WalletBridgeCredentialStore {
    /**
     * Returns a stored credential by wallet-local identifier.
     */
    public suspend fun getCredential(id: String): WalletBridgeStoredCredential?

    /**
     * Lists all credentials in this store.
     */
    public suspend fun listCredentials(): List<WalletBridgeStoredCredential>

    /**
     * Adds or replaces a credential entry.
     */
    public suspend fun addCredential(entry: WalletBridgeStoredCredential)

    /**
     * Removes a credential by wallet-local identifier.
     *
     * @return `true` when a credential existed and was removed.
     */
    public suspend fun removeCredential(id: String): Boolean
}

/**
 * DID document entry exchanged with Swift custom DID stores.
 *
 * @property did Stable DID string.
 * @property documentJson Serialized DID document JSON object.
 */
public data class WalletBridgeStoredDid(
    public val did: String,
    public val documentJson: String,
)

/**
 * Swift-facing DID document store override.
 */
public interface WalletBridgeDidStore {
    /**
     * Returns a stored DID document by DID string.
     */
    public suspend fun getDid(did: String): WalletBridgeStoredDid?

    /**
     * Lists all DID documents in this store.
     */
    public suspend fun listDids(): List<WalletBridgeStoredDid>

    /**
     * Adds or replaces a DID document entry.
     */
    public suspend fun addDid(entry: WalletBridgeStoredDid)

    /**
     * Removes a DID document by DID string.
     *
     * @return `true` when a DID existed and was removed.
     */
    public suspend fun removeDid(did: String): Boolean
}

private fun WalletBridgePersistence.toMobileWalletPersistence(
    databaseKeyProvider: WalletBridgeDatabaseEncryptionKeyProvider?,
): MobileWalletPersistence = MobileWalletPersistence(
    databaseKey = databaseKey.toMobileWalletDatabaseKey(databaseKeyProvider),
    credentialStore = credentialStore?.let(::BridgeCredentialStore),
    didStore = didStore?.let(::BridgeDidStore),
)

private fun WalletBridgeDatabaseKeyConfiguration.toMobileWalletDatabaseKey(
    databaseKeyProvider: WalletBridgeDatabaseEncryptionKeyProvider?,
): MobileWalletDatabaseKey = when (this) {
    WalletBridgeDatabaseKeyConfiguration.Managed ->
        MobileWalletDatabaseKey.Managed

    WalletBridgeDatabaseKeyConfiguration.Provided ->
        MobileWalletDatabaseKey.Provided(
            provider = BridgeDatabaseEncryptionKeyProvider(
                databaseKeyProvider
                    ?: throw IllegalArgumentException("Provided database-key persistence requires a database key provider"),
            )
        )
}

private class BridgeDatabaseEncryptionKeyProvider(
    private val bridgeProvider: WalletBridgeDatabaseEncryptionKeyProvider,
) : DatabaseEncryptionKeyProvider {
    override suspend fun getOrCreateKey(walletId: String, databaseName: String): DatabaseEncryptionKey {
        val key = bridgeProvider.getOrCreateKey(walletId, databaseName)
        return DatabaseEncryptionKey(
            keyId = key.keyId,
            material = key.material,
        )
    }

    override suspend fun deleteKey(walletId: String, databaseName: String) {
        bridgeProvider.deleteKey(walletId, databaseName)
    }
}

private class BridgeCredentialStore(
    private val bridgeStore: WalletBridgeCredentialStore,
) : WalletCredentialStore {
    override suspend fun getCredential(id: String): StoredCredential? =
        bridgeStore.getCredential(id)?.toStoredCredential()

    override suspend fun listCredentials(): Flow<StoredCredential> =
        bridgeStore.listCredentials().map { it.toStoredCredential() }.asFlow()

    override suspend fun addCredential(entry: StoredCredential) {
        bridgeStore.addCredential(entry.toBridgeStoredCredential())
    }

    override suspend fun removeCredential(id: String): Boolean =
        bridgeStore.removeCredential(id)
}

private class BridgeDidStore(
    private val bridgeStore: WalletBridgeDidStore,
) : WalletDidStore {
    override suspend fun getDid(did: String): WalletDidEntry? =
        bridgeStore.getDid(did)?.toWalletDidEntry()

    override suspend fun listDids(): Flow<WalletDidEntry> =
        bridgeStore.listDids().map { it.toWalletDidEntry() }.asFlow()

    override suspend fun addDid(entry: WalletDidEntry) {
        bridgeStore.addDid(entry.toBridgeStoredDid())
    }

    override suspend fun removeDid(did: String): Boolean =
        bridgeStore.removeDid(did)
}

private suspend fun WalletBridgeStoredCredential.toStoredCredential(): StoredCredential {
    val (_, credential) = CredentialParser.detectAndParse(serializedCredential)
    return StoredCredential(
        id = id,
        credential = credential,
        label = label,
        addedAt = addedAt?.let(Instant::parse),
        metadata = metadataJson?.let { Json.decodeFromString(JsonObject.serializer(), it) },
    )
}

private fun StoredCredential.toBridgeStoredCredential() = WalletBridgeStoredCredential(
    id = id,
    serializedCredential = credential.serializedForBridgeStorage(),
    format = credential.format,
    label = label,
    addedAt = addedAt?.toString(),
    metadataJson = metadata?.let { Json.encodeToString(JsonObject.serializer(), it) },
)

private fun DigitalCredential.serializedForBridgeStorage(): String =
    (this as? SelectivelyDisclosableVerifiableCredential)?.signedWithDisclosures?.takeIf { it.isNotBlank() }
        ?: signed?.takeIf { it.isNotBlank() }
        ?: credentialData.toString()

private fun WalletBridgeStoredDid.toWalletDidEntry() = WalletDidEntry(
    did = did,
    document = Json.parseToJsonElement(documentJson).jsonObject,
)

private fun WalletDidEntry.toBridgeStoredDid() = WalletBridgeStoredDid(
    did = did,
    documentJson = Json.encodeToString(JsonObject.serializer(), document),
)

/**
 * Coarse error category for Swift bridge failures.
 */
@Serializable
public enum class WalletBridgeErrorCategory {
    /** Input supplied by the caller is invalid. */
    invalidInput,

    /** Request validation failed and its error response could not be sent safely. */
    presentationValidation,

    /** Network communication failed. */
    network,

    /** Issuer-side processing failed. */
    issuer,

    /** Verifier-side processing failed. */
    verifier,

    /** Wallet storage access failed. */
    storage,

    /** Cryptographic operation failed. */
    crypto,

    /** Requested credential could not be found. */
    credentialNotFound,

    /** The operation was cancelled. */
    cancelled,

    /** Key-use authorization was unavailable or was not completed. */
    authorization,

    /** A payment could not be reviewed or authorized. */
    paymentConsent,

    /** Unexpected wallet failure that does not fit a narrower category. */
    internalFailure,

    /** The local semantic status warning changed after host review. */
    credentialStatusReviewChanged,
}

/**
 * An OpenID4VP validation error retained locally because remote reporting was unsafe.
 * @property errorCode Original OpenID4VP protocol error code.
 * @property message Original request-validation message.
 * @property responseSafetyFailure Reason the error response was not sent.
 */
@Serializable
public data class WalletBridgePresentationValidationFailure(
    public val errorCode: MobileWalletPresentationErrorCode,
    public val message: String,
    public val responseSafetyFailure: String,
)

/**
 * Serializable error returned to Swift callers when a bridge operation fails.
 *
 * @property category Coarse failure category.
 * @property message Human-readable failure message.
 * @property causeClass Kotlin exception class name when available.
 * @property paymentConsentFailure Stable payment failure when paymentConsent is the category.
 * @property presentationValidationFailure Protocol error and separate response-safety reason.
 * @property authorizationFailure Stable key-use authorization failure when authorization is the category.
 */
@Serializable
public class WalletBridgeError internal constructor(
    public val category: WalletBridgeErrorCategory,
    public val message: String,
    public val causeClass: String? = null,
    public val authorizationFailure: KeyUseAuthorizationFailure? = null,
    public val paymentConsentFailure: PaymentConsentFailure? = null,
    public val presentationValidationFailure: WalletBridgePresentationValidationFailure? = null,
) {
    init {
        require((category == WalletBridgeErrorCategory.presentationValidation) == (presentationValidationFailure != null)) {
            "Presentation validation bridge errors must include exactly one validation failure"
        }
        require((category == WalletBridgeErrorCategory.paymentConsent) == (paymentConsentFailure != null)) {
            "Payment consent bridge errors must include exactly one payment failure"
        }
        require((category == WalletBridgeErrorCategory.authorization) == (authorizationFailure != null)) {
            "Authorization bridge errors must include exactly one authorization failure"
        }
    }
    internal companion object {
        fun fromThrowable(throwable: Throwable): WalletBridgeError {
            val authorizationFailure = (throwable as? KeyUseAuthorizationException)?.failure
            val paymentFailure = (throwable as? PaymentConsentException)?.reason
            val presentationFailure = throwable as? UnsafePresentationErrorResponseException
            val category = when {
                presentationFailure != null -> WalletBridgeErrorCategory.presentationValidation
                throwable is CredentialStatusReviewChangedException -> WalletBridgeErrorCategory.credentialStatusReviewChanged
                paymentFailure != null -> WalletBridgeErrorCategory.paymentConsent
                authorizationFailure != null -> WalletBridgeErrorCategory.authorization
                throwable is CancellationException -> WalletBridgeErrorCategory.cancelled
                throwable is IllegalArgumentException -> WalletBridgeErrorCategory.invalidInput
                throwable is PreviewSessionException -> WalletBridgeErrorCategory.invalidInput
                throwable is WalletPersistenceException -> WalletBridgeErrorCategory.storage
                else -> WalletBridgeErrorCategory.internalFailure
            }

            return WalletBridgeError(
                category = category,
                message = throwable.message ?: throwable::class.simpleName ?: "Unknown wallet error",
                causeClass = throwable::class.simpleName,
                authorizationFailure = authorizationFailure,
                paymentConsentFailure = paymentFailure,
                presentationValidationFailure = presentationFailure?.let {
                    WalletBridgePresentationValidationFailure(
                        errorCode = it.error.code.toMobileErrorCode(),
                        message = it.error.message,
                        responseSafetyFailure = it.responseSafetyFailure.message ?: "Unsafe response channel",
                    )
                },
            )
        }
    }
}

/**
 * Result wrapper used by Swift bridge operations.
 */
public sealed interface WalletBridgeResult<out T> {
    /**
     * Successful bridge operation result.
     *
     * @property value Value returned by the wallet operation.
     */
    public data class Success<T>(public val value: T) : WalletBridgeResult<T>

    /**
     * Failed bridge operation result.
     *
     * @property error Structured bridge error returned to Swift callers.
     */
    public data class Failure(public val error: WalletBridgeError) : WalletBridgeResult<Nothing>
}

/**
 * Swift-friendly public verification material.
 * @property issuer Exact credential issuer identifier to trust.
 * @property publicJwkJson Independently configured public verification key as JWK JSON.
 * @property algorithm Allowed JWS algorithm identifier for this key.
 */
public data class WalletBridgePaymentCredentialIssuer(
    public val issuer: String,
    public val publicJwkJson: String,
    public val algorithm: String = "ES256",
) {
    internal fun toCore(): id.walt.wallet2.consent.PaymentCredentialIssuer = id.walt.wallet2.consent.PaymentCredentialIssuer(
        issuer, publicJwkJson, id.walt.crypto2.jose.JwsAlgorithm.entries.first { it.identifier == algorithm },
    )
}

/**
 * Successful preparation; failures use the normal result channel.
 * @property consent Prepared review, or null when this selection requires no SD-JWT TS-12 review.
 */
public data class WalletBridgePaymentConsentPreparation(public val consent: id.walt.wallet2.consent.PreparedPaymentConsent?)
