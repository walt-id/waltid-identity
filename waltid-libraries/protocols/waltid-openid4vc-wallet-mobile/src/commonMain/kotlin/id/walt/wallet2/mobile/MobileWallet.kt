@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import id.walt.sdjwt.SdJwtDisclosureReader
import id.walt.wallet2.handlers.resolvedSdJwtVcTypes

import id.walt.mdoc.readertrust.MdocReaderAuthenticationTrustEvaluator
import id.walt.mdoc.readertrust.ReaderTrustEvaluator
import id.walt.wallet2.consent.*
import id.walt.wallet2.handlers.CredentialHolderBinding
import id.walt.wallet2.handlers.ReviewedCredentialSelection
import id.walt.wallet2.handlers.WalletIssuanceIntegrationApi
import id.walt.wallet2.handlers.WalletIssuanceReviewState
import id.walt.wallet2.handlers.WalletCredentialSelection
import id.walt.wallet2.handlers.WalletScaPresentationAuthorizer
import id.walt.credentials.formats.MdocsCredential
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportFactory
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.crypto.utils.ShaUtils
import id.walt.did.dids.Crypto2DidService
import id.walt.did.dids.DidService
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.status.CredentialStatusRefreshMode
import id.walt.wallet2.status.CredentialStatusRefreshResult
import id.walt.wallet2.status.WalletCredentialReference
import id.walt.wallet2.status.WalletCredentialStatusSnapshot
import id.walt.wallet2.status.reviewGuard
import id.walt.wallet2.data.WalletCredentialIdIndex
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.mobile.identity.SigningIdentityKeyPolicy
import id.walt.wallet2.mobile.identity.SigningIdentityState
import id.walt.wallet2.data.HolderDidPolicy
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.persistence.keys.MobileWalletKeyStore
import id.walt.wallet2.handlers.WalletIssuanceSessionStore
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.wallet2.handlers.KeyAttestationProvider
import id.walt.wallet2.handlers.KeyAttestationProviderResolver
import id.walt.wallet2.walletprovider.WalletProviderHttpClient
import id.walt.wallet2.walletprovider.walletProviderVerificationKey
import id.walt.wallet2.data.WalletSessionEvent
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.wallet2.handlers.PresentationCredentialOption
import id.walt.wallet2.handlers.PresentationCredentialRequirement
import id.walt.wallet2.handlers.PresentationCredentialSelection
import id.walt.wallet2.handlers.PresentationDisclosureSelection
import id.walt.wallet2.handlers.PresentationPreviewHandle
import id.walt.wallet2.handlers.PreviewSessionException
import id.walt.wallet2.handlers.PreparedPresentationReview
import id.walt.wallet2.handlers.PreviewPresentationRequest
import id.walt.wallet2.handlers.PreviewPresentationResult
import id.walt.wallet2.handlers.RejectPresentationRequest
import id.walt.wallet2.handlers.PreviewDcApiPresentationRequest
import id.walt.wallet2.handlers.SubmitPresentationRequest
import id.walt.wallet2.handlers.SubmitDcApiPresentationRequest
import id.walt.wallet2.handlers.WalletIssuanceAuthorizationCallback
import id.walt.wallet2.handlers.WalletIssuanceAuthorization
import id.walt.wallet2.handlers.WalletIssuanceHandler
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceContinuation
import id.walt.wallet2.handlers.WalletIssuanceBatchSession
import id.walt.wallet2.handlers.WalletIssuanceSessionRequest
import id.walt.wallet2.handlers.WalletIssuanceSessionService
import id.walt.wallet2.handlers.WalletPresentationHandler
import id.walt.wallet2.handlers.RejectIssuedCredentialRequest
import id.waltid.openid4vci.wallet.attestation.ClientAttestationAssembler
import id.waltid.openid4vci.wallet.attestation.HttpWalletAttestationProvider
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.prefixes.ClientId
import id.walt.openid4vp.clientidprefix.prefixes.DecentralizedIdentifier
import id.walt.openid4vp.clientidprefix.prefixes.OpenIdFederation
import id.walt.openid4vp.clientidprefix.prefixes.PreRegistered
import id.walt.openid4vp.clientidprefix.prefixes.RedirectUri
import id.walt.openid4vp.clientidprefix.prefixes.Unsupported
import id.walt.openid4vp.clientidprefix.prefixes.VerifierAttestation
import id.walt.openid4vp.clientidprefix.prefixes.X509Hash
import id.walt.openid4vp.clientidprefix.prefixes.X509SanDns
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import id.waltid.openid4vp.wallet.DcApiWallet
import io.ktor.client.HttpClient
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.serialization.cbor.CborByteString
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.credentialTypeMetadata
import id.walt.wallet2.data.WalletCredentialSummary
import id.walt.wallet2.data.readCredentialSummaries
import kotlinx.coroutines.flow.flow

internal object MobileDidSupport {
    private val initializationMutex = Mutex()
    private var initialized = false

    suspend fun ensureInitialized() = initializationMutex.withLock {
        if (!initialized) {
            DidService.minimalInit()
            initialized = true
        }
    }
}

/**
 * Credential entry suitable for mobile UI lists and detail display.
 *
 * The credential content is exposed as a JSON string so Kotlin, Swift, and other
 * consumers can decode it with native platform tools without depending on Kotlinx
 * JSON value types in the public mobile API.
 *
 * @property id Wallet-local credential identifier.
 * @property format Credential format, such as `jwt_vc_json`, `vc+sd-jwt`, or `mso_mdoc`.
 * @property issuer Issuer identifier extracted from the credential when available.
 * @property subject Subject identifier extracted from the credential when available.
 * @property label Optional display label stored with the credential.
 * @property addedAt ISO-8601 timestamp string for when the credential was added, when known.
 * @property credentialDataJson Parsed credential data encoded as JSON for app-side display.
 * @property metadataJson Optional arbitrary metadata stored alongside the credential as JSON.
 */
public data class MobileWalletCredential(
    public val id: String,
    public val format: String,
    public val issuer: String?,
    public val subject: String?,
    public val label: String?,
    public val addedAt: String?,
    public val credentialDataJson: String,
    public val metadataJson: String? = null,
)

/**
 * Result of answering an OpenID4VP presentation request.
 *
 * Each subtype represents the next action required from the host app. This keeps
 * mutually exclusive response artifacts out of the same result instance.
 */
public sealed interface MobileWalletPresentationResult {
    /** The protocol response still requires a host-app delivery action. */
    public sealed interface Prepared : MobileWalletPresentationResult {
        /** The host app must open [url] to deliver the protocol response. */
        public data class OpenUrl(
            /** URL the host app must open to deliver the protocol response. */
            public val url: String,
        ) : Prepared

        /** The host app must render [html] so its self-submitting form can deliver the protocol response. */
        public data class SubmitForm(
            /** HTML document the host app must render to deliver the protocol response. */
            public val html: String,
        ) : Prepared
    }

    /** The protocol response was transmitted and the verifier returned a JSON response. */
    public sealed interface Transmitted : MobileWalletPresentationResult {
        /** Raw verifier response body encoded as JSON. */
        public val verifierResponseJson: String

        /** The verifier accepted the protocol response. */
        public data class Succeeded(
            override val verifierResponseJson: String,
            /** Optional post-response redirect for the host app to open. */
            public val redirectUrl: String? = null,
        ) : Transmitted

        /** The verifier rejected or could not process the protocol response. */
        public data class Failed(
            override val verifierResponseJson: String,
        ) : Transmitted
    }
}

/**
 * OAuth 2.0 client-attestation configuration used during mobile issuance.
 *
 * The wallet uses this configuration to request a client attestation JWT from the
 * enterprise client-attester service and attach the resulting proof to token requests.
 *
 * @property baseUrl Base URL of the deployment that hosts the attester service.
 * @property attesterPath Path to the attester endpoint, relative to [baseUrl].
 * @property bearerToken Optional bearer token for protected attester endpoints.
 * @property hostHeader Optional `Host` header override for tunneled local tests.
 */
public data class WalletAttestationConfig(
    public val baseUrl: String,
    public val attesterPath: String,
    public val bearerToken: String = "",
    public val hostHeader: String = "",
)

/**
 * Opt-in Enterprise Wallet Provider used for wallet instance and key attestations.
 *
 * The default address is the hosted Enterprise Stack demo. That deployment does not yet run the
 * wallet-provider feature, and [servicePath] is not provisioned. Apps should supply a provisioned destination.
 *
 * @property baseUrl Origin of the Enterprise API, without a service path.
 * @property servicePath Wallet-provider target, `organization.tenant.service`.
 * @property bearerToken Optional bearer token for the wallet-provider API. Empty sends no Authorization header.
 * @property hostHeader Optional `Host` header override for tunneled local tests.
 * @property composition `wia`, `ka`, or `wia_ka`. Must match a composition that provider is configured to mint.
 */
public data class WalletProviderConfig(
    public val baseUrl: String = id.walt.wallet2.walletprovider.EnterpriseDemoWalletProvider.BASE_URL,
    public val servicePath: String = id.walt.wallet2.walletprovider.EnterpriseDemoWalletProvider.SERVICE_PATH,
    public val bearerToken: String = "",
    public val hostHeader: String = "",
    public val composition: String = "wia_ka",
) {
    /** Returns a diagnostic description containing only the attestation composition. */
    override fun toString(): String = "WalletProviderConfig(composition=$composition)"
}

/**
 * One wallet's selected provider and the source of its current request credential.
 *
 * @property config Provider endpoint and attestation settings for this wallet.
 * @property bearerToken Reads the current bearer token before each provider request. Defaults to
 * [WalletProviderConfig.bearerToken]. A null or blank result sends the request without an Authorization header.
 */
public class WalletProviderConnection(
    public val config: WalletProviderConfig,
    public val bearerToken: suspend () -> String? = { config.bearerToken },
)

/** Registration adapters select their projection at platform factory wiring; presentation uses full records. */
internal enum class MobileWalletRegistryProjection { Full, MdocIdentity, AndroidPicker }

/**
 * Android and iOS facade for the walt.id wallet SDK.
 *
 * Use [MobileWalletFactory] to create instances with the correct platform storage, key provider,
 * and SQLDelight driver. The facade keeps the public mobile API intentionally small while delegating
 * protocol work to the core wallet handlers.
 */
public class MobileWallet internal constructor(
    walletId: String,
    private val keyStore: MobileWalletKeyStore,
    private val didStore: WalletDidStore,
    private val credentialStore: WalletCredentialStore,
    automaticHolderDid: (suspend () -> String?)? = null,
    private val issuanceSessionStore: WalletIssuanceSessionStore? = null,
    private val runKeyUseAuthorizationPreflight: suspend (MobileWalletKeyType, KeyUseAuthorizationPolicy) -> KeyUseAuthorizationSupport =
        { _, _ -> error("This MobileWallet does not support key-use authorization preflight") },
    private val defaultKeyUseAuthorizationPolicy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.BiometricCurrentSet,
    private val generateAndPersistHolderKey: suspend (MobileWalletKeyType, KeyUseAuthorizationPolicy) -> id.walt.crypto2.keys.Key =
        { _, _ -> error("Holder key creation requires the persistent mobile wallet factory") },
    private val attestationConfig: WalletAttestationConfig? = null,
    private val attestationProvider: id.waltid.openid4vci.wallet.attestation.WalletAttestationProvider? = null,
    walletProviderConfig: WalletProviderConfig? = null,
    walletProviderSource: (() -> WalletProviderConnection?)? = null,
    private val preferredLocales: List<String> = emptyList(),
    transactionDataProfiles: List<MobileWalletTransactionDataProfile> = emptyList(),
    private val transactionDataProfilesLoader: (suspend () -> List<MobileWalletTransactionDataProfile>)? = null,
    private val clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
    private val credentialIssuerMetadataTrustResolver: CredentialIssuerMetadataTrustResolver? = null,
    private val credentialRegistry: MobileWalletCredentialRegistry = UnavailableMobileWalletCredentialRegistry,
    private val registrationProjection: MobileWalletRegistryProjection = MobileWalletRegistryProjection.Full,
    private val readerTrustEvaluator: ReaderTrustEvaluator = MdocReaderAuthenticationTrustEvaluator,
    private val onEvent: suspend (MobileWalletEvent) -> Unit = {},
    private val onDigitalCredentialRegistryChanged: suspend () -> Unit = {},
    private val closePersistence: () -> Unit = {},
    private val preparePersistenceForDeletion: suspend () -> Unit = {},
    private val deleteLocalPersistence: suspend () -> Unit = {},
    private val statusMaintenance: StatusMaintenanceEnrollmentStore? = null,
    private val managedCredentialStatus: Boolean = false,
    private val proximityTransportFactory: BleProximityTransportFactory? = null,
    private val proximityNfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
    private val proximityWifiAwareTransportFactory: WifiAwareProximityTransportFactory? = null,
    /**
     * Issuance transport override. The configured iOS engine disables Foundation response caching.
     * A supplied client must also prevent automatic caching of sensitive issuance responses.
     */
    private val issuanceHttpClient: HttpClient? = null,
    private val scaAuthorizer: WalletScaPresentationAuthorizer? = null,
    paymentCredentialIssuers: List<PaymentCredentialIssuer> = emptyList(),
    paymentMetadataHttpClient: HttpClient? = null,
    createSigningIdentityManager: ((MobileWalletLifecycle, suspend () -> Unit) -> id.walt.wallet2.mobile.identity.SigningIdentityManager)? = null,
) {
    private val lifecycle = MobileWalletLifecycle()
    private val disclosureReader = walletDisclosureReader()
    private suspend inline fun <T> withCredentialReads(crossinline block: suspend () -> T): T = lifecycle.use {
        val reader = disclosureReader
        if (reader == null) block() else withContext(reader) { block() }
    }

    private var localStoresCleared = false
    private val paymentConsentPolicy = PaymentConsentPolicy(
        PaymentConsentResolver(paymentCredentialIssuers, paymentMetadataHttpClient), preferredLocales,
    )
    private val eventStream = MobileWalletEventStream()
    /**
     * Buffered stream of recent issuance and presentation events emitted by this wallet.
     */
    public val events: Flow<MobileWalletEvent> = eventStream.events

    private val transactionDataProfilesMutex = Mutex()
    private var loadedTransactionDataProfiles = transactionDataProfiles.takeIf { transactionDataProfilesLoader == null }

    private suspend fun transactionDataProfiles(): List<MobileWalletTransactionDataProfile> =
        transactionDataProfilesMutex.withLock {
            loadedTransactionDataProfiles ?: requireNotNull(transactionDataProfilesLoader).invoke().also {
                loadedTransactionDataProfiles = it
            }
        }

    private val registrationMutex = Mutex()
    private val lastRegistrationResult = MutableStateFlow<MobileWalletCredentialRegistrationResult?>(null)

    private val ownedProviderTransport = lazy { HttpClient { followRedirects = false } }

    private val providerConnection by lazy {
        if (walletProviderSource != null) walletProviderSource() else walletProviderConfig?.let { WalletProviderConnection(it) }
    }
    private val walletProviderClient by lazy {
        providerConnection?.let { connection ->
            val config = connection.config
            WalletProviderHttpClient(
                baseUrl = config.baseUrl,
                servicePath = config.servicePath,
                bearerToken = connection.bearerToken,
                hostHeader = config.hostHeader,
                composition = config.composition,
                httpClient = issuanceHttpClient ?: ownedProviderTransport.value,
                verificationKeyFromJwt = { jwt ->
                    walletProviderVerificationKey(jwt) { pem ->
                        X509CertificateUtil.parseCertificatePem(pem)
                            .restoreSubjectPublicKey(CryptoRuntime(defaultSoftwareKeyProviders()))
                    }
                },
            )
        }
    }

    private val walletProviderComposition get() = providerConnection?.config?.composition

    private val ownedAttestationProvider = lazy {
        attestationConfig?.let { HttpWalletAttestationProvider(it.baseUrl, it.attesterPath, it.bearerToken, it.hostHeader) }
    }

    private fun attestationAssembler(): ClientAttestationAssembler? = when {
        walletProviderComposition?.includesWalletInstanceAttestation() == true ->
            ClientAttestationAssembler(checkNotNull(walletProviderClient))
        attestationProvider != null -> ClientAttestationAssembler(attestationProvider)
        else -> ownedAttestationProvider.value?.let(::ClientAttestationAssembler)
    }

    private val issuanceSessionState = id.walt.wallet2.handlers.WalletIssuanceSessionState(walletId, issuanceSessionStore)

    private val wallet = Wallet(
        id = walletId,
        keyStores = listOf(keyStore),
        didStore = didStore,
        holderDidPolicy = HolderDidPolicy.OptIn(automaticHolderDid),
        credentialStores = listOf(credentialStore),
    ).attachIssuanceSessionState(issuanceSessionState).also { created ->
        if (managedCredentialStatus) created.configureCredentialStatusService {
            id.walt.wallet2.status.WalletCredentialStatusService.managed(
                it, disclosureReader ?: EmptyCoroutineContext, ::managedCredentialStatusTrustPolicy,
            )
        }
        if (walletProviderSource != null) {
            created.attachKeyAttestationProviderResolver { configuredKeyAttester() }
        } else if (walletProviderConfig?.composition?.includesKeyAttestation() == true) {
            created.attachKeyAttestationProvider(checkNotNull(walletProviderClient))
        }
    }

    /**
     * Attaches the provider used when an issuer requires key attestation in a credential proof.
     * This runtime dependency must be reattached whenever the wallet is recreated.
     */
    public fun attachKeyAttestationProvider(provider: KeyAttestationProvider): MobileWallet = apply {
        wallet.attachKeyAttestationProvider(provider)
    }

    /**
     * Resolves the issuer-specific key attester first. A null result delegates to the configured
     * Wallet Provider if it supports key attestation. A failure stops issuance. Reattach on reopen.
     */
    public fun attachKeyAttestationProviderResolver(
        resolver: KeyAttestationProviderResolver,
    ): MobileWallet = apply {
        wallet.attachKeyAttestationProviderResolver { issuer -> resolver.resolve(issuer) ?: configuredKeyAttester() }
    }

    private fun configuredKeyAttester(): KeyAttestationProvider? =
        if (walletProviderComposition?.includesKeyAttestation() == true) walletProviderClient else null


    private val annexCEngine = MobileWalletAnnexCEngine(
        wallet = wallet,
        readerTrustEvaluator = readerTrustEvaluator,
        selectedRegistryCredentials = ::selectedRegistryCredentials,
    )
    private val proximityCoordinator = ProximityCoordinator(
        wallet = wallet,
        bleTransportFactory = proximityTransportFactory,
        nfcHostPlatformAdapter = proximityNfcHostPlatformAdapter,
        wifiAwareTransportFactory = proximityWifiAwareTransportFactory,
    )

    /**
     * Checks the exact BLE roles selected by [configuration] without creating keys, UUIDs, listeners,
     * scanners, or advertisers.
     */
    public suspend fun proximityPresentationCapabilities(
        configuration: ProximityConfiguration = ProximityConfiguration(),
    ): ProximityCapabilities = lifecycle.use {
        proximityCoordinator.capabilities(configuration)
    }

    /**
     * Starts one single-use in-person presentation session.
     *
     * Only one proximity session may be active for this wallet. A second start fails before any
     * transaction material or radio resource is created.
     */
    public suspend fun startProximityPresentation(
        configuration: ProximityConfiguration = ProximityConfiguration(),
    ): ProximitySession = lifecycle.use {
        proximityCoordinator.start(configuration)
    }

    // Both engines share the same wallet-owned session state and lock. Local operations must
    // work before onboarding completes and when a provider is unavailable.
    private val localIssuanceService = lazy { createIssuanceSessions(null) }
    private val localSessions by localIssuanceService
    private val attestedIssuanceService = lazy { attestationAssembler()?.let(::createIssuanceSessions) }
    private val issuanceSessions get() = attestedIssuanceService.value ?: localSessions

    private fun createIssuanceSessions(assembler: ClientAttestationAssembler?) = WalletIssuanceSessionService(
        wallet = wallet,
        attestationAssembler = assembler,
        metadataTrustResolver = credentialIssuerMetadataTrustResolver,
        onEvent = ::emitSessionEvent,
        runtimeState = issuanceSessionState,
        httpClient = issuanceHttpClient,
    )

    private val signingIdentityManager = createSigningIdentityManager?.invoke(lifecycle, ::syncDigitalCredentialRegistration)

    /** Signing identity creation, backup and restoration; recovery integrations are explicitly configured. */
    public val signingIdentity: id.walt.wallet2.mobile.identity.SigningIdentityManager
        get() = checkNotNull(signingIdentityManager) { "Identity lifecycle requires the persistent mobile wallet factory" }


    /**
     * Explicitly creates holder keys for a requested issuance batch using the platform key policy.
     * Pass [didMethod] (for example, "key") to register a DID for each key. The default creates keys only.
     * The returned keys remain wallet-owned. For keys scoped to acceptance, use
     * [MobileWalletCredentialHolders.NewKeys]; preview never generates keys.
     */
    public suspend fun createIssuanceHolderKeys(
        count: Int,
        keyType: MobileWalletKeyType? = null,
        didMethod: String? = null,
        keyUseAuthorizationPolicy: KeyUseAuthorizationPolicy? = null,
    ): List<MobileWalletHolderBinding> = lifecycle.use {
        require(count >= 1) { "At least one holder key must be requested" }
        if (didMethod != null) MobileDidSupport.ensureInitialized()
        val created = mutableListOf<MobileWalletHolderBinding>()
        try {
            repeat(count) {
                currentCoroutineContext().ensureActive()
                val key = generateAndPersistHolderKey(keyType ?: MobileWalletKeyType.secp256r1,
                    keyUseAuthorizationPolicy ?: defaultKeyUseAuthorizationPolicy)
                created += MobileWalletHolderBinding(key.id.value)
                currentCoroutineContext().ensureActive()
                if (didMethod != null) {
                    val registered = Crypto2DidService.registerByKey(didMethod, key)
                    created[created.lastIndex] = MobileWalletHolderBinding(key.id.value, registered.did)
                    didStore.addDid(WalletDidEntry(registered.did, registered.didDocument.toJsonObject()))
                }
            }
            currentCoroutineContext().ensureActive()
            return@use created
        } catch (cause: Throwable) {
            cleanupHolderKeys(created, cause)
            throw cause
        }
    }

    @OptIn(WalletIssuanceIntegrationApi::class)
    private suspend fun <T> withIssuanceSelections(
        credentials: List<MobileWalletCredentialSelection>?,
        operation: suspend (
            List<ReviewedCredentialSelection>?,
            (suspend (WalletIssuanceBatchSession, List<WalletCredentialSelection>?) -> List<WalletCredentialSelection>?)?,
            () -> Unit,
        ) -> T,
    ): T {
        if (credentials == null) return operation(null, null) {}
        val reviewed = credentials.map { selection ->
            val configuration = selection.credentialConfigurationId
            val dataset = selection.credentialIdentifier
            when (val holders = selection.holders) {
                is MobileWalletCredentialHolders.Existing -> ReviewedCredentialSelection.Existing(WalletCredentialSelection(
                    configuration, dataset, holders.bindings.map { CredentialHolderBinding(it.keyId, it.did) },
                ))
                is MobileWalletCredentialHolders.NewKeys -> ReviewedCredentialSelection.NewKeys(configuration, dataset, holders.count)
            }
        }
        val generated = mutableListOf<MobileWalletHolderBinding>()
        var accepted = false
        var failure: Throwable? = null
        try {
            return operation(reviewed, { session, _ ->
                reviewed.map { selection ->
                    when (selection) {
                        is ReviewedCredentialSelection.Existing -> selection.selection
                        is ReviewedCredentialSelection.NewKeys -> {
                            require(session.offer.credentials.any { it.configurationId == selection.credentialConfigurationId }) {
                                "Credential configuration was not offered"
                            }
                            require(selection.count in 1..(session.batchSize ?: 1)) { "Requested copies exceed the issuer's batch limit" }
                            val state = signingIdentityManager?.state()
                            val identity = (state as? SigningIdentityState.Active)?.identity
                            check(state == null || identity != null) { "The wallet requires an active signing identity" }
                            val keys = createIssuanceHolderKeys(selection.count, keyUseAuthorizationPolicy = identity?.authorization)
                            generated += keys
                            WalletCredentialSelection(selection.credentialConfigurationId, selection.credentialIdentifier,
                                keys.map { CredentialHolderBinding(it.keyId, it.did) })
                        }
                    }
                }
            }, { accepted = true })
        } catch (cause: Throwable) {
            failure = cause
            throw cause
        } finally {
            if (!accepted) cleanupHolderKeys(generated, failure)
        }
    }

    private suspend fun cleanupHolderKeys(bindings: List<MobileWalletHolderBinding>, cause: Throwable?) =
        withContext(NonCancellable) {
            var failure = cause
            fun remember(error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
            for (binding in bindings) {
                try { binding.did?.let { didStore.removeDid(it) } }
                catch (error: Throwable) { remember(error) }
                try { keyStore.removeKey(binding.keyId) }
                catch (error: Throwable) { remember(error) }
            }
            if (cause == null) failure?.let { throw it }
        }

    /** Checks whether a key-use authorization request is supported without creating or persisting a key. */
    public suspend fun keyUseAuthorizationPreflight(
        keyType: MobileWalletKeyType = MobileWalletKeyType.secp256r1,
        keyUseAuthorizationPolicy: KeyUseAuthorizationPolicy = defaultKeyUseAuthorizationPolicy,
    ): KeyUseAuthorizationSupport = lifecycle.use {
        runKeyUseAuthorizationPreflight(keyType, keyUseAuthorizationPolicy)
    }


    /**
     * Resolves an offer and starts a bound OpenID4VCI 1.0 issuance session.
     *
     * This operation only resolves and previews the offer. For authorization-code offers,
     * [beginAuthorizationIssuance] creates the browser request after the user accepts the offer.
     */
    public suspend fun startIssuance(
        request: MobileWalletIssuanceRequest,
    ): WalletIssuanceBatchSession = lifecycle.use {
        issuanceSessions.startBatch(request.toSessionRequest(), preferredLocales)
    }

    /** Checks whether this review is retained and whether its holder choices can still change. */
    public suspend fun issuanceReviewState(sessionId: String): WalletIssuanceReviewState = lifecycle.use {
        localSessions.reviewState(sessionId)
    }

    /**
     * Starts the authorization-code browser request for an accepted issuance session.
     *
     * State, PKCE, PAR, client attestation, and the callback continuation are created only by
     * this explicit acceptance transition. Retry a retained review with the same [credentials].
     */
    @OptIn(WalletIssuanceIntegrationApi::class)
    public suspend fun beginAuthorizationIssuance(
        sessionId: String,
        credentials: List<MobileWalletCredentialSelection>? = null,
    ): WalletIssuanceAuthorization = lifecycle.use {
        withIssuanceSelections(credentials) { reviewed, prepare, accepted ->
            issuanceSessions.beginAuthorization(sessionId, reviewed, prepare, accepted)
        }
    }

    /**
     * Continues a reviewed offer. Resend the same [credentials] if the outcome allows an offer retry.
     * Accepted credentials reuse their original keys and proof bindings. Start a new offer to change them.
     * A single-configuration offer can use the default holder if no explicit choices have been submitted.
     */
    @OptIn(WalletIssuanceIntegrationApi::class)
    public suspend fun continuePreAuthorizedIssuance(
        sessionId: String,
        transactionCode: String? = null,
        credentials: List<MobileWalletCredentialSelection>? = null,
    ): WalletIssuanceOutcome = lifecycle.use {
        withIssuanceSelections(credentials) { reviewed, prepare, accepted ->
            issuanceSessions.continuePreAuthorized(
                sessionId = sessionId,
                transactionCode = transactionCode?.ifBlank { null },
                reviewedSelections = reviewed,
                prepareCredentials = prepare,
                onCredentialsAccepted = accepted,
            )
        }.alsoRefreshDigitalCredentialRegistration()
    }

    /**
     * Validates and consumes a browser callback bound to an authorization-code session.
     *
     * The callback target, OAuth state, authorization code, PKCE verifier, issuer metadata, and
     * selected holder key are all taken from or checked against the authoritative session record.
     */
    public suspend fun continueAuthorizationIssuance(
        sessionId: String,
        callbackUri: String,
    ): WalletIssuanceOutcome = lifecycle.use {
        issuanceSessions.continueAuthorization(
                WalletIssuanceAuthorizationCallback(
                    sessionId = sessionId,
                    callbackUri = callbackUri,
                )
            ).alsoRefreshDigitalCredentialRegistration()
    }

    /** Approves only outstanding proofs with the selections and holder keys accepted before the token exchange. */
    public suspend fun retryIssuanceSigning(sessionId: String): WalletIssuanceOutcome = lifecycle.use {
        issuanceSessions.retrySigning(sessionId).alsoRefreshDigitalCredentialRegistration()
    }

    /** Declines outstanding signing and preserves credentials already delivered or deferred by the issuer. */
    public suspend fun declineIssuanceSigning(sessionId: String): WalletIssuanceOutcome = lifecycle.use {
        localSessions.declineSigning(sessionId)
    }

    /** Cancels an active issuance session and discards its protocol continuation material. */
    public suspend fun cancelIssuance(sessionId: String): WalletIssuanceOutcome = lifecycle.use {
        localSessions.cancel(sessionId)
    }

    /** Recovers retained deferred handles after an interrupted flow or wallet recreation. */
    public suspend fun listDeferredIssuance(): List<WalletIssuanceContinuation> = lifecycle.use {
        localSessions.listIssuanceContinuations()
    }

    /**
     * Reports OpenID4VCI `credential_deleted` for a credential the holder rejected instead of storing.
     *
     * Isolated fetch (`storeInWallet=false`) returns the `notificationId` to pass here with the same
     * access token. Delivery is Bearer-only and best-effort: a missing issuer notification endpoint is
     * a no-op. Session-based receive already posts `credential_accepted` / `credential_failure` through
     * the issuance engine.
     *
     * @param notificationId OpenID4VCI `notification_id` from the credential response.
     * @param accessToken Access token used to obtain the credential.
     * @param credentialIssuerBaseUrl Issuer identifier used to resolve `notification_endpoint` when
     * [notificationEndpoint] is omitted.
     * @param notificationEndpoint Explicit OpenID4VCI notification endpoint, when already known.
     * @param eventDescription Optional issuer-facing description.
     */
    public suspend fun rejectIssuedCredential(
        notificationId: String,
        accessToken: String,
        credentialIssuerBaseUrl: String? = null,
        notificationEndpoint: String? = null,
        eventDescription: String? = null,
    ) {
        val request = RejectIssuedCredentialRequest(
            notificationId = notificationId,
            accessToken = accessToken,
            credentialIssuerBaseUrl = credentialIssuerBaseUrl,
            notificationEndpoint = notificationEndpoint,
            eventDescription = eventDescription,
        )
        val client = issuanceHttpClient
        if (client != null) {
            WalletIssuanceHandler.rejectIssuedCredential(request, client)
        } else {
            WalletIssuanceHandler.rejectIssuedCredential(request)
        }
    }

    /** Polls a typed deferred credential result returned by a previous issuance continuation. */
    public suspend fun resumeDeferredIssuance(
        deferredCredentialId: String,
    ): WalletIssuanceOutcome = lifecycle.use {
        issuanceSessions.resumeDeferred(deferredCredentialId).alsoRefreshDigitalCredentialRegistration()
    }

    /**
     * Re-registers platform credential metadata whenever a transition actually stored a credential.
     *
     * [WalletIssuanceOutcome.Deferred] and [WalletIssuanceOutcome.Failed] are both included because
     * either can report credentials that were already stored before the session stopped advancing.
     *
     * The outcome is returned unchanged: a credential that was stored has been issued, so a platform
     * registry that could not be updated afterwards must not present itself as an issuance failure.
     */
    private suspend fun WalletIssuanceOutcome.alsoRefreshDigitalCredentialRegistration(): WalletIssuanceOutcome =
        also {
            val storedCredentialIds = when (it) {
                is WalletIssuanceOutcome.Stored -> it.credentialIds
                is WalletIssuanceOutcome.Deferred -> it.storedCredentialIds
                is WalletIssuanceOutcome.Failed -> it.storedCredentialIds
                is WalletIssuanceOutcome.Cancelled -> emptyList()
            }
            if (storedCredentialIds.isNotEmpty()) syncDigitalCredentialRegistration()
        }

    private suspend fun MobileWalletIssuanceRequest.toSessionRequest(): WalletIssuanceSessionRequest {
        val active = if (keyId == null) signingIdentityManager?.state() else null
        check(active == null || active is SigningIdentityState.Active) { "The wallet requires an active signing identity" }
        val selectedKeyId = keyId ?: active?.identity?.keyId ?: keyStore.getDefaultKeyMaterial()?.keyId
            ?: error("No holder key is available for credential issuance")
        if (keyPolicy != SigningIdentityKeyPolicy.GeneralPurpose) {
            requireNotNull(signingIdentityManager) { "Restricted holder-key policy requires a managed signing identity" }
                .requireKeyPolicy(selectedKeyId, keyPolicy)
        }
        val (url, json) = when (val source = offer) {
            is MobileWalletCredentialOffer.Uri -> Url(source.value.trim()) to null
            is MobileWalletCredentialOffer.InlineJson -> null to Json.parseToJsonElement(source.value).jsonObject
        }
        return WalletIssuanceSessionRequest(
            offerUrl = url, offerJson = json, keyId = selectedKeyId, did = did,
            clientId = clientId, redirectUri = Url(redirectUri.trim()),
        )
    }

    /**
     * Lists all credentials currently stored in the mobile wallet.
     *
     * @return Credential entries, including display JSON, ordered by the underlying credential store.
     */
    public suspend fun credentials(): List<MobileWalletCredential> = withCredentialReads {
        wallet.streamAllCredentials().map { it.toMobileWalletCredential() }.toList()
    }

    /** Returns card metadata without loading signed payloads from an indexed mobile store. */
    public suspend fun credentialSummaries(): List<WalletCredentialSummary> = lifecycle.use {
        credentialStore.readCredentialSummaries()
    }

    /** Reads one full credential and its local status when a caller opens its details. */
    public suspend fun credentialRead(credentialId: String): MobileWalletCredentialRead? = withCredentialReads {
        wallet.credentialStatuses().readCredential(credentialId)?.let { read ->
            MobileWalletCredentialRead(read.credential.toMobileWalletCredential(), read.status, read.evaluatedAt.toString())
        }
    }

    private fun StoredCredential.toMobileWalletCredential(): MobileWalletCredential {
        val meta = toMetadata()
        return MobileWalletCredential(id = meta.id, format = meta.format, issuer = meta.issuer,
            subject = meta.subject, label = meta.label, addedAt = meta.addedAt?.toString(),
            credentialDataJson = credential.credentialData.encodeJsonObject(),
            metadataJson = metadata?.let { Json.encodeToString(JsonObject.serializer(), it) })
    }

    /** Reads credentials with typed, local status metadata without rebuilding them for status updates. */
    public suspend fun credentialReads(): List<MobileWalletCredentialRead> = withCredentialReads {
        wallet.readCredentialsWithStatus().map { read ->
            MobileWalletCredentialRead(read.credential.toMobileWalletCredential(), read.status, read.evaluatedAt.toString())
        }
    }

    /** Initial and conflated status-only snapshots; observation does not retain network work. */
    public val credentialStatuses: Flow<WalletCredentialStatusSnapshot> = flow {
        val service = lifecycle.use { wallet.credentialStatuses() }
        emitAll(service.observe())
    }

    /** Explicit wallet-owned checks; omitted IDs select all stored credentials. */
    public suspend fun refreshCredentialStatuses(
        credentialIds: List<String>? = null,
        mode: CredentialStatusRefreshMode = CredentialStatusRefreshMode.IF_DUE,
    ): List<CredentialStatusRefreshResult> {
        val service = lifecycle.use { wallet.credentialStatuses() }
        require(credentialIds == null || credentialIds.isNotEmpty())
        return service.refresh(credentialIds?.mapTo(mutableSetOf()) { WalletCredentialReference(0, it) }, mode)
    }

    /** Current local status; no issuer request is made by this operation. */
    public suspend fun credentialStatusSnapshot(): WalletCredentialStatusSnapshot = withCredentialReads {
        wallet.credentialStatuses().snapshot()
    }

    /** Acknowledges only the notice version presented to the holder. */
    public suspend fun acknowledgeCredentialStatusNotice(credentialId: String, version: String): Unit = lifecycle.use {
        wallet.credentialStatuses().acknowledgeNotice(WalletCredentialReference(0, credentialId), version)
    }

    /** Makes the local status stream reread encrypted snapshots written by another handle. */
    public suspend fun invalidateCredentialStatusSnapshot(): Unit = lifecycle.use {
        wallet.notifyCredentialStatusInventoryChanged()
    }

    /** Reads the background opt-in for this managed wallet, or null for an unsupported store. */
    public suspend fun credentialStatusMaintenanceEnrollment(): CredentialStatusMaintenanceEnrollment? =
        lifecycle.use { statusMaintenance?.get() }

    /**
     * Reconciles maintenance with the host's automatic-check preference.
     * Disabling automatic checks retires the grant while preserving consent. Set [resumePaused]
     * only for an explicit re-enable. On startup a paused enrollment stays paused.
     */
    public suspend fun reconcileCredentialStatusMaintenance(
        automaticChecks: Boolean,
        resumePaused: Boolean = false,
    ): CredentialStatusMaintenanceEnrollment? = lifecycle.use { statusMaintenance?.reconcile(automaticChecks, resumePaused) }

    /** Updates the existing wallet's opt-in. The app calls this from its authorized foreground flow. */
    public suspend fun setCredentialStatusMaintenance(
        preference: CredentialStatusMaintenancePreference,
    ): CredentialStatusMaintenanceEnrollment? = lifecycle.use { statusMaintenance?.set(preference) }

    /**
     * Stops this instance's work and releases its database. Stored credentials can be reopened.
     * Pending OpenID4VP and Digital Credentials previews belong to the wallet ID in this process.
     * A reopened instance can use an unexpired handle. On dismissal, call [discardPresentationPreview]
     * or [discardDigitalCredentialPreview] to release the request immediately.
     */
    public suspend fun close(): Unit = lifecycle.close {
        stopWalletWork()
        closePersistence()
    }

    private suspend fun stopWalletWork() {
        disclosureReader?.close()
        proximityCoordinator.shutdown()
        wallet.awaitCredentialStatusServiceClose()
        if (attestedIssuanceService.isInitialized()) attestedIssuanceService.value?.close()
        if (localIssuanceService.isInitialized()) localSessions.close()
        if (ownedAttestationProvider.isInitialized()) ownedAttestationProvider.value?.close()
        if (ownedProviderTransport.isInitialized()) ownedProviderTransport.value.close()
    }

    /** Returns the native adapter's current runtime capability snapshot. */
    public fun digitalCredentialCapabilities(): MobileWalletDigitalCredentialCapabilities =
        credentialRegistry.capabilities

    /**
     * Outcome of the most recent platform registry synchronization, or null before the first one.
     *
     * Signing-key activation/initialization and credential storage/removal synchronize the registry afterwards
     * and does not fail if that synchronization does not succeed, so this is where an application
     * learns that the platform projection is stale. Recover by calling
     * [refreshDigitalCredentialRegistration] again; the wallet store it projects is unaffected.
     */
    public val digitalCredentialRegistration: StateFlow<MobileWalletCredentialRegistrationResult?> =
        lastRegistrationResult.asStateFlow()

    /**
     * Synchronizes platform credential metadata to a minimal view of the current wallet state.
     *
     * Raw credentials, issuer-signed payloads, and private keys are never registered, and neither
     * are the SD-JWT VC infrastructure claims listed in [SD_JWT_INFRASTRUCTURE_CLAIMS]. The adapter
     * receives the remaining decoded claims and projects them into its platform index. The native
     * iOS adapter receives only mdoc identifiers and document types, without processing claims or
     * artwork. Custom adapters continue to receive full records. Android
     * retains compound and embedded media fields for presence matching without registering their
     * values; those fields cannot satisfy an exact-value constraint in the platform matcher.
     *
     * This is the retry entry point: it is safe to call at any time, and calling it again after a
     * failure re-publishes the current wallet state. It reports an adapter failure through the
     * returned result and [digitalCredentialRegistration], and only propagates an exception if
     * reading the wallet's own credentials failed, or the caller was cancelled. Refreshes on this
     * wallet serialize snapshot creation and publication; a queued retry reads the current store.
     */
    public suspend fun refreshDigitalCredentialRegistration(): MobileWalletCredentialRegistrationResult = lifecycle.use {
        updateDigitalCredentialRegistration()
    }

    private suspend fun updateDigitalCredentialRegistration(): MobileWalletCredentialRegistrationResult = registrationMutex.withLock {
        currentCoroutineContext().ensureActive()
        val records = try {
            registryRecords(registrationProjection)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            lastRegistrationResult.value = MobileWalletCredentialRegistrationResult(
                available = false,
                registeredEntryCount = 0,
                reason = failure.message ?: failure::class.simpleName ?: "Credential registration failed",
            )
            throw failure
        }
        currentCoroutineContext().ensureActive()
        val presentationResult = runCatching {
            credentialRegistry.replace(registryId = digitalCredentialRegistryId(), records = records)
        }.getOrElse { failure ->
            if (failure is CancellationException) throw failure
            MobileWalletCredentialRegistrationResult(
                available = false,
                registeredEntryCount = 0,
                reason = failure.message ?: failure::class.simpleName ?: "Credential registration failed",
            )
        }
        currentCoroutineContext().ensureActive()
        // Creation options advertise issuance capability and must not share the presentation
        // replace lifecycle; failures here do not roll back a successful presentation projection.
        runCatching {
            credentialRegistry.registerCreationOptions()
        }.onFailure { failure ->
            if (failure is CancellationException) throw failure
        }
        currentCoroutineContext().ensureActive()
        lastRegistrationResult.value = presentationResult
        presentationResult
    }

    /**
     * Synchronizes the platform registry after the wallet store has already changed.
     *
     * The credential change is committed by the time this runs, so neither a registry nor a host
     * failure may turn a completed operation into a failed one; the outcome is reported through
     * [digitalCredentialRegistration] instead. The host is notified even when publishing failed,
     * because an earlier projection may still be pending.
     */
    private suspend fun syncDigitalCredentialRegistration() {
        runCatching { updateDigitalCredentialRegistration() }.onFailure { failure ->
            if (failure is CancellationException) throw failure
            // The failed snapshot was reported while holding registrationMutex.
        }
        runCatching { onDigitalCredentialRegistryChanged() }.onFailure { failure ->
            if (failure is CancellationException) throw failure
        }
    }

    /**
     * Removes one credential and re-publishes the native registry to reject stale selections.
     *
     * The removal is authoritative: the returned value reports whether the credential store removed
     * the credential, regardless of whether the platform registry could be updated afterwards.
     */
    public suspend fun deleteCredential(credentialId: String): Boolean = lifecycle.use {
        val removed = credentialStore.removeCredential(credentialId)
        wallet.notifyCredentialStatusInventoryChanged()
        syncDigitalCredentialRegistration()
        return@use removed
    }

    /**
     * Resolves an OS-mediated OpenID4VP request and returns consent metadata without releasing a credential.
     * The caller-provided origin must already have been asserted by the platform adapter. For an
     * unsigned request, the returned [MobileWalletDigitalCredentialPreview.verifiedOrigin] is the
     * authenticated requester identity and [MobileWalletDigitalCredentialRequestInfo.clientId]
     * remains null because the untrusted request-supplied `client_id` is ignored. For a signed
     * request, [MobileWalletDigitalCredentialRequestInfo.clientId] is the authenticated Request
     * Object client identifier after signature verification against [clientIdTrustConfiguration].
     * Unsigned (`openid4vp-v1-unsigned`) and signed (`openid4vp-v1-signed`) Digital Credentials
     * requests are accepted. Multisigned is not.
     */
    public suspend fun previewDigitalCredentialPresentation(
        request: MobileWalletDigitalCredentialRequest,
    ): MobileWalletDigitalCredentialPreview = previewDigitalCredentialPresentation(request, compact = false)

    /** Preview for a host that renders the effective claims from [reviewDigitalCredentialPresentation]. */
    public suspend fun previewDigitalCredentialPresentationForClaimReview(
        request: MobileWalletDigitalCredentialRequest,
    ): MobileWalletDigitalCredentialPreview = previewDigitalCredentialPresentation(request, compact = true)

    private suspend fun previewDigitalCredentialPresentation(
        request: MobileWalletDigitalCredentialRequest,
        compact: Boolean,
    ): MobileWalletDigitalCredentialPreview = withCredentialReads {
        require(request.protocol != MobileWalletDigitalCredentialProtocols.ISO_MDOC_ANNEX_C) {
            "ISO 18013-7 Annex C requests use the dedicated Annex C facade"
        }
        val selectedCredentialIds = selectedRegistryCredentials(request.selectedRegistryEntryIds)
            ?.mapTo(linkedSetOf()) { it.id }

        val result = WalletPresentationHandler.previewDcApiPresentation(
            wallet = wallet,
            request = PreviewDcApiPresentationRequest(
                protocol = request.protocol,
                data = Json.parseToJsonElement(request.dataJson).jsonObject,
                origin = request.verifiedOrigin,
                eligibleCredentialIds = selectedCredentialIds,
            ),
            transactionDataTypeRegistry = { authorizationRequest ->
                if (authorizationRequest.transactionData.isNullOrEmpty()) TransactionDataTypeRegistry()
                else transactionDataProfiles().toTransactionDataTypeRegistry()
            },
            clientIdTrustConfiguration = clientIdTrustConfiguration,
            onEvent = ::emitSessionEvent,
        )
        val authorizationRequest = result.resolvedRequest.authorizationRequest
        val profilesByType = loadedTransactionDataProfiles.orEmpty().associateBy { it.type }

        return@withCredentialReads MobileWalletDigitalCredentialPreview(
            requestId = result.requestId,
            protocol = request.protocol,
            verifiedOrigin = result.resolvedRequest.origin,
            request = authorizationRequest.toMobileDigitalCredentialRequestInfo(
                preferredLocales = preferredLocales,
                transactionData = result.transactionData.map { item ->
                    val profile = profilesByType[item.type]
                    MobileWalletTransactionDataItem(
                        type = item.type,
                        displayName = profile?.displayName ?: item.type,
                        credentialQueryIds = item.credentialQueryIds,
                        supportedFields = profile?.fields.orEmpty(),
                        rawJson = item.rawJson.encodeJsonObject(),
                        detailsJson = item.details.encodeJsonObject(),
                    )
                },
            ),
            credentialOptions = result.credentialOptions.map { it.toMobileCredentialOption(compact) },
            credentialRequirements = result.credentialRequirements.map { it.toMobileCredentialRequirement() },
            readerAuthentication = MobileWalletReaderAuthentication.NOT_APPLICABLE,
            readerTrust = null,
        )
    }

    /** Resolves payment instructions for the chosen DC API credentials without signing. */
    public suspend fun prepareDigitalCredentialPaymentConsent(
        requestId: String,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        did: String? = null,
    ): PreparedPaymentConsent? = withCredentialReads {
        WalletPresentationHandler.prepareDcApiPaymentConsent(
            wallet, SubmitDcApiPresentationRequest(requestId,
                selectedCredentialOptions.map { PresentationCredentialSelection(it.queryId, it.credentialId) },
                selectedDisclosureOptions?.map { PresentationDisclosureSelection(it.queryId, it.credentialId, it.path) }, did = did),
            paymentConsentPolicy,
        )
    }

    /** Cancels a retained DC API review, including an in-flight native authorization. */
    public suspend fun discardDigitalCredentialPreview(requestId: String): Unit = lifecycle.use {
        WalletPresentationHandler.discardDcApiPreview(wallet, requestId)
    }

    /** Provider reviews use cached observations; this method never starts a status request. */
    public suspend fun submitStatusReviewedDigitalCredentialPresentation(
        requestId: String,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        reviewedStatus: Map<String, String>,
        did: String? = null, paymentConsentRevision: String? = null,
    ): MobileWalletDigitalCredentialResponse {
        val credentials = selectedCredentialOptions.toList()
        val disclosures = selectedDisclosureOptions?.toList()
        val revisions = reviewedStatus.toMap()
        val guard = lifecycle.use { wallet.credentialStatuses().reviewGuard(credentials.mapTo(mutableSetOf()) { it.credentialId }, revisions) }
        lifecycle.use { guard.check() }
        return withContext(guard) {
            submitDigitalCredentialPresentation(requestId, credentials, disclosures, did, paymentConsentRevision)
        }
    }

    /**
     * Builds a response for a retained Digital Credentials preview. No network transport is performed.
     * Without [paymentConsentRevision], the host is responsible for platform-confirmed payment consent.
     * A supplied revision is checked against the prepared app review. Native SCA authorization applies
     * to both paths.
     */
    public suspend fun submitDigitalCredentialPresentation(
        requestId: String,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        did: String? = null,
        paymentConsentRevision: String? = null,
    ): MobileWalletDigitalCredentialResponse = withCredentialReads {
        require(selectedCredentialOptions.isNotEmpty()) { "At least one credential must be selected after consent" }
        val response = WalletPresentationHandler.submitDcApiPresentation(
            wallet = wallet,
            request = SubmitDcApiPresentationRequest(
                requestId = requestId,
                selectedCredentialOptions = selectedCredentialOptions.map {
                    PresentationCredentialSelection(it.queryId, it.credentialId)
                },
                selectedDisclosureOptions = selectedDisclosureOptions?.map {
                    PresentationDisclosureSelection(it.queryId, it.credentialId, it.path)
                },
                did = did,
                paymentConsentRevision = paymentConsentRevision,
            ),
            transactionDataTypeRegistry = loadedTransactionDataProfiles.orEmpty().toTransactionDataTypeRegistry(),
            onEvent = ::emitSessionEvent,
            scaAuthorizer = scaAuthorizer,
            paymentConsentPolicy = paymentConsentPolicy.takeIf { paymentConsentRevision != null },
        )
        return@withCredentialReads response.toMobileDigitalCredentialResponse()
    }

    /** Builds the single-field OpenID4VP DC API error object required by Appendix A. */
    public fun digitalCredentialErrorResponse(protocol: String, error: String): MobileWalletDigitalCredentialResponse =
        DcApiWallet.buildErrorResponse(
            protocol = id.waltid.openid4vp.wallet.DcApiRequestProtocol.fromValue(protocol),
            error = WalletPresentFunctionality2.OID4VPErrorCode.entries.firstOrNull { it.code == error }
                ?: throw IllegalArgumentException("Unsupported OpenID4VP error code"),
        ).toMobileDigitalCredentialResponse()

    /** Parses a raw Annex C `DeviceRequest` into the shape a consent screen can render. */
    public fun parseAnnexCDeviceRequest(deviceRequestBase64Url: String): MobileWalletAnnexCParsedRequest =
        annexCEngine.parseDeviceRequest(deviceRequestBase64Url)

    /**
     * Reads an Annex C request out of a platform-neutral Digital Credentials request.
     *
     * Platforms that hand the wallet the whole request up front - Android Credential Manager - deliver
     * the raw `deviceRequest`/`encryptionInfo` pair inside [MobileWalletDigitalCredentialRequest.dataJson].
     * That envelope shape is Annex C's, so it is decoded here rather than in each platform adapter.
     * Apple's provider extension has no such envelope and constructs
     * [MobileWalletAnnexCRequest] from its parsed request instead.
     */
    public fun annexCRequest(request: MobileWalletDigitalCredentialRequest): MobileWalletAnnexCRequest =
        annexCEngine.annexCRequest(request)

    /** Previews an ISO 18013-7 Annex C request without signing or releasing credentials. */
    public suspend fun previewAnnexCPresentation(request: MobileWalletAnnexCRequest): MobileWalletAnnexCPreview = withCredentialReads {
        annexCEngine.preview(request)
    }

    /** Cached status review for a platform-owned Annex C request; no issuer status requests. */
    public suspend fun submitStatusReviewedAnnexCPresentation(
        submission: MobileWalletAnnexCSubmission, reviewedStatus: Map<String, String>,
    ): MobileWalletDigitalCredentialResponse {
        val captured = submission.copy(selectedCredentialOptions = submission.selectedCredentialOptions.toList())
        val revisions = reviewedStatus.toMap()
        val guard = lifecycle.use { wallet.credentialStatuses().reviewGuard(captured.selectedCredentialOptions.mapTo(mutableSetOf()) { it.credentialId }, revisions) }
        lifecycle.use { guard.check() }
        return withContext(guard) { submitAnnexCPresentation(captured) }
    }

    /** Verifies the raw post-consent request, builds device authentication in KMP, and HPKE-encrypts the response. */
    public suspend fun submitAnnexCPresentation(
        submission: MobileWalletAnnexCSubmission,
    ): MobileWalletDigitalCredentialResponse = withCredentialReads {
        annexCEngine.submit(submission)
    }

    /**
     * Presents matching wallet credentials to an OpenID4VP verifier request.
     *
     * This immediate submission API is intended for callers that already handled
     * request review and user consent. Apps that need to display verifier details,
     * credential choices, selective disclosures, or transaction data should use
     * [previewPresentation] followed by [submitPresentation]. SD-JWT TS-12 payments additionally
     * require [preparePaymentConsent] and explicit confirmation; this shortcut rejects them.
     *
     * @param requestUrl Authorization request URL received from the verifier.
     * @param did Optional DID override for selecting the wallet DID used in the presentation.
     * @param runPolicies Optional override for verifier policy execution in the core presentation handler.
     * @return The prepared host action or transmitted verifier outcome.
     */
    public suspend fun present(
        requestUrl: String,
        did: String? = null,
        runPolicies: Boolean? = null,
    ): MobileWalletPresentationResult = withCredentialReads {
        val preview = when (val result = previewPresentationForClaimReview(requestUrl)) {
            is MobileWalletPresentationPreviewResult.Invalid -> {
                // Match the protocol shortcut: malformed transaction data remains a local failure.
                if (result.errorCode == MobileWalletPresentationErrorCode.invalidTransactionData) {
                    discardPresentationPreview(result.previewHandle)
                    throw IllegalArgumentException(result.message)
                }
                return@withCredentialReads rejectPresentation(result.previewHandle)
            }
            is MobileWalletPresentationPreviewResult.Ready -> result.preview
        }
        submitPrivatePreview(preview, did, runPolicies)
    }

    internal suspend fun submitPrivatePreview(
        preview: MobileWalletPresentationPreview,
        did: String?,
        runPolicies: Boolean?,
    ): MobileWalletPresentationResult = try {
        val selected = preview.credentialOptions.groupBy { it.queryId }.values.flatMap { options ->
            (if (options.first().multiple) options else options.take(1)).map { option ->
                MobileWalletPresentationCredentialSelection(option.queryId, option.credentialId)
            }
        }
        submitPresentation(preview.previewHandle, selected, did = did, runPolicies = runPolicies)
    } catch (failure: Throwable) {
        // Only an explicit preview gives the caller a handle to retry.
        withContext(NonCancellable) {
            try {
                WalletPresentationHandler.discardPreview(wallet, PresentationPreviewHandle(preview.previewHandle.value))
            } catch (_: PreviewSessionException) {
                // Submission already consumed the preview or it expired.
            }
        }
        throw failure
    }

    /**
     * Resolves and previews an OpenID4VP presentation request without submitting credentials.
     * Protocol failures with a validated response destination are returned as [MobileWalletPresentationPreviewResult.Invalid].
     * Validation errors that cannot be answered safely throw
     * [id.waltid.openid4vp.wallet.UnsafePresentationErrorResponseException], preserving the protocol
     * error and the separate response-safety failure. Resolution failures remain local exceptions.
     */
    public suspend fun previewPresentation(requestUrl: String): MobileWalletPresentationPreviewResult =
        previewPresentation(requestUrl, compact = false)

    /** Preview for a host that renders the effective claims from [reviewPresentation]. */
    public suspend fun previewPresentationForClaimReview(requestUrl: String): MobileWalletPresentationPreviewResult =
        previewPresentation(requestUrl, compact = true)

    private suspend fun previewPresentation(requestUrl: String, compact: Boolean): MobileWalletPresentationPreviewResult = withCredentialReads {
        val result = WalletPresentationHandler.previewPresentationWithTrust(
            wallet = wallet,
            request = PreviewPresentationRequest(
                requestUrl = Url(requestUrl.trim()),
            ),
            transactionDataTypeRegistry = { authorizationRequest ->
                if (authorizationRequest.transactionData.isNullOrEmpty()) TransactionDataTypeRegistry()
                else transactionDataProfiles().toTransactionDataTypeRegistry()
            },
            clientIdTrustConfiguration = clientIdTrustConfiguration,
            onEvent = ::emitSessionEvent,
        )

        return@withCredentialReads when (result) {
            is PreviewPresentationResult.Invalid ->
                MobileWalletPresentationPreviewResult.Invalid(
                    previewHandle = MobileWalletPresentationPreviewHandle(result.handle.value),
                    request = result.authorizationRequest.toMobileRequestContext(
                        preferredLocales = preferredLocales,
                        resolvedAuthorizationRequest = result.resolvedAuthorizationRequest,
                    ),
                    errorCode = result.error.code.toMobileErrorCode(),
                    message = result.error.message,
                )

            is PreviewPresentationResult.Ready -> {
                val profilesByType = loadedTransactionDataProfiles.orEmpty().associateBy { it.type }
                val transactionData = result.transactionData.map { item ->
                    val profile = profilesByType[item.type]
                    MobileWalletTransactionDataItem(
                        type = item.type,
                        displayName = profile?.displayName ?: item.type,
                        credentialQueryIds = item.credentialQueryIds,
                        supportedFields = profile?.fields.orEmpty(),
                        rawJson = item.rawJson.encodeJsonObject(),
                        detailsJson = item.details.encodeJsonObject(),
                    )
                }
                MobileWalletPresentationPreviewResult.Ready(
                    MobileWalletPresentationPreview(
                        previewHandle = MobileWalletPresentationPreviewHandle(result.handle.value),
                        request = result.authorizationRequest.toMobileRequestInfo(
                            preferredLocales = preferredLocales,
                            resolvedAuthorizationRequest = result.resolvedAuthorizationRequest,
                            responseEncryption = result.responseEncryption,
                            transactionData = transactionData,
                        ),
                        credentialOptions = result.credentialOptions.map { it.toMobileCredentialOption(compact) },
                        credentialRequirements = result.credentialRequirements.map { it.toMobileCredentialRequirement() },
                    )
                )
            }
        }
    }

    /** Recomputes exactly what the selected credentials disclose, without signing or sending. */
    public suspend fun reviewPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        did: String? = null,
    ): MobileWalletPreparedPresentationReview = withCredentialReads {
        WalletPresentationHandler.reviewPresentation(wallet,
            SubmitPresentationRequest(PresentationPreviewHandle(previewHandle.value),
                selectedCredentialOptions.map { PresentationCredentialSelection(it.queryId, it.credentialId) },
                selectedDisclosureOptions?.map { PresentationDisclosureSelection(it.queryId, it.credentialId, it.path) }, did = did)
        ).toMobileReview()
    }

    /** Same selection review for a retained Digital Credentials API request. */
    public suspend fun reviewDigitalCredentialPresentation(
        requestId: String,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        did: String? = null,
    ): MobileWalletPreparedPresentationReview = withCredentialReads {
        WalletPresentationHandler.reviewDcApiPresentation(wallet,
            SubmitDcApiPresentationRequest(requestId,
                selectedCredentialOptions.map { PresentationCredentialSelection(it.queryId, it.credentialId) },
                selectedDisclosureOptions?.map { PresentationDisclosureSelection(it.queryId, it.credentialId, it.path) }, did = did)
        ).toMobileReview()
    }

    /** Resolves authoritative payment instructions for the current credential/disclosure selection. */
    public suspend fun preparePaymentConsent(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        did: String? = null,
    ): PreparedPaymentConsent? = withCredentialReads {
        WalletPresentationHandler.preparePaymentConsent(
            wallet, SubmitPresentationRequest(PresentationPreviewHandle(previewHandle.value),
                selectedCredentialOptions.map { PresentationCredentialSelection(it.queryId, it.credentialId) },
                selectedDisclosureOptions?.map { PresentationDisclosureSelection(it.queryId, it.credentialId, it.path) }, did = did),
            paymentConsentPolicy,
        )
    }

    /** Uses the exact semantic warnings rendered by the host, including after native authorization. */
    public suspend fun submitStatusReviewedPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        reviewedStatus: Map<String, String>,
        did: String? = null, runPolicies: Boolean? = null, paymentConsentRevision: String? = null,
    ): MobileWalletPresentationResult {
        val credentials = selectedCredentialOptions.toList()
        val disclosures = selectedDisclosureOptions?.toList()
        val revisions = reviewedStatus.toMap()
        val guard = lifecycle.use { wallet.credentialStatuses().reviewGuard(credentials.mapTo(mutableSetOf()) { it.credentialId }, revisions) }
        lifecycle.use { guard.check() }
        return withContext(guard) {
            submitPresentation(previewHandle, credentials, disclosures, did, runPolicies, paymentConsentRevision)
        }
    }

    /**
     * Submits a presentation using the credential options selected by the user from [previewPresentation].
     */
    public suspend fun submitPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        did: String? = null,
        runPolicies: Boolean? = null,
        paymentConsentRevision: String? = null,
    ): MobileWalletPresentationResult = withCredentialReads {
        WalletPresentationHandler.submitPresentation(
            wallet = wallet,
            request = SubmitPresentationRequest(
                previewHandle = PresentationPreviewHandle(previewHandle.value),
                selectedCredentialOptions = selectedCredentialOptions.map {
                    PresentationCredentialSelection(
                        queryId = it.queryId,
                        credentialId = it.credentialId,
                    )
                },
                selectedDisclosureOptions = selectedDisclosureOptions?.map {
                    PresentationDisclosureSelection(
                        queryId = it.queryId,
                        credentialId = it.credentialId,
                        path = it.path,
                    )
                },
                did = did,
                paymentConsentRevision = paymentConsentRevision,
                runPolicies = runPolicies,
            ),
            transactionDataTypeRegistry = loadedTransactionDataProfiles.orEmpty().toTransactionDataTypeRegistry(),
            onEvent = ::emitSessionEvent,
            scaAuthorizer = scaAuthorizer,
            paymentConsentPolicy = paymentConsentPolicy,
        ).toMobilePresentationResult()
    }

    /** Discards a reviewed presentation after local dismissal. */
    public suspend fun discardPresentationPreview(previewHandle: MobileWalletPresentationPreviewHandle): Unit = lifecycle.use {
        WalletPresentationHandler.discardPreview(
            wallet = wallet,
            handle = PresentationPreviewHandle(previewHandle.value),
        )
    }

    /** Rejects a reviewed presentation request and consumes its preview handle. */
    public suspend fun rejectPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        errorCode: MobileWalletPresentationErrorCode? = null,
        errorDescription: String? = null,
    ): MobileWalletPresentationResult = lifecycle.use {
        WalletPresentationHandler.rejectPresentation(
            wallet = wallet,
            request = RejectPresentationRequest(
                previewHandle = PresentationPreviewHandle(previewHandle.value),
                errorCode = errorCode?.errorCode,
                errorDescription = errorDescription,
            ),
            onEvent = ::emitSessionEvent,
        ).toMobilePresentationResult()
    }

    /**
     * Deletes local wallet material owned by this mobile wallet instance.
     *
     * A running wallet or signing-identity operation rejects deletion before changing anything.
     * Once admitted, the instance is permanently closed and cleanup survives caller cancellation.
     * Platform key/database removal cannot roll back. On failure, retry this method on the same
     * instance; other operations remain closed. Successful deletion is idempotent.
     */
    public suspend fun deleteWallet(): Unit = lifecycle.delete {
        stopWalletWork()
        try {
            if (!localStoresCleared) {
                preparePersistenceForDeletion()
                statusMaintenance?.retire()
                localSessions.use { it.closeSessions() }
                WalletPresentationHandler.clearPreviews(wallet)
                keyStore.listKeys().toList().forEach { key -> keyStore.removeKey(key.keyId) }
                orderedCredentialIds().forEach { id -> credentialStore.removeCredential(id) }
                didStore.listDids().toList().forEach { did -> didStore.removeDid(did.did) }
                syncDigitalCredentialRegistration()
                localStoresCleared = true
            }
        } finally {
            closePersistence()
        }
        deleteLocalPersistence()
    }

    private suspend fun emitSessionEvent(event: WalletSessionEvent) {
        val mobileEvent = event.toMobileWalletEvent()
        eventStream.tryEmit(mobileEvent)
        onEvent(mobileEvent)
    }

    private fun PresentationCredentialOption.toMobileCredentialOption(compact: Boolean): MobileWalletPresentationCredentialOption =
        MobileWalletPresentationCredentialOption(
            queryId = queryId,
            credentialId = credentialId,
            multiple = multiple,
            format = format,
            issuer = issuer,
            subject = subject,
            label = label,
            credentialDataJson = if (compact && disclosures.any { it.requested } &&
                format in setOf("mso_mdoc", "dc+sd-jwt", "vc+sd-jwt")) {
                credentialData.credentialTypeMetadata().encodeJsonObject()
            } else credentialData.encodeJsonObject(),
            disclosures = disclosures.map { disclosure ->
                MobileWalletPresentationDisclosure(
                    path = disclosure.path,
                    name = disclosure.name,
                    valueJson = Json.encodeToString(JsonElement.serializer(), disclosure.value),
                    displayValue = disclosure.value.displayValue(),
                    selectivelyDisclosable = disclosure.selectivelyDisclosable,
                    required = disclosure.required,
                    selectable = disclosure.selectable,
                    requested = disclosure.requested,
                )
            },
            metadataJson = metadata?.encodeJsonObject(),
        )

    private fun PresentationCredentialRequirement.toMobileCredentialRequirement(): MobileWalletPresentationCredentialRequirement =
        MobileWalletPresentationCredentialRequirement(options = options)

    private fun DcApiCredentialResponse.toMobileDigitalCredentialResponse(): MobileWalletDigitalCredentialResponse =
        MobileWalletDigitalCredentialResponse(
            protocol = protocol,
            dataJson = Json.encodeToString(JsonObject.serializer(), data),
        )

    private fun digitalCredentialRegistryId(): String =
        "waltid-${ShaUtils.calculateSha256Base64Url(wallet.id).take(24)}"

    private fun registryEntryId(id: String): String =
        "dc-${ShaUtils.calculateSha256Base64Url("${wallet.id}\u0000$id").take(32)}"

    private suspend fun orderedCredentialIds(): List<String> =
        if (credentialStore is WalletCredentialIdIndex) credentialStore.orderedCredentialIds()
        else credentialStore.listCredentials().map { it.id }.toList()

    /** No platform selection permits discovery. A stale selection must never widen the request. */
    private suspend fun selectedRegistryCredentials(entryIds: List<String>): List<StoredCredential>? {
        if (entryIds.isEmpty()) return null
        val remaining = entryIds.toMutableSet()
        val selected = orderedCredentialIds().mapNotNull { id ->
            val entry = registryEntryId(id)
            if (!remaining.remove(entry)) return@mapNotNull null
            val stored = credentialStore.getCredential(id)
            if (stored?.id != id || stored.registryTypes().isEmpty()) throw MobileWalletStaleRegistryEntryException(entry)
            stored
        }
        remaining.firstOrNull()?.let { throw MobileWalletStaleRegistryEntryException(it) }
        return selected
    }

    private suspend fun StoredCredential.registryTypes(): List<String> {
        val mdoc = credential as? MdocsCredential
        if (mdoc != null) return listOf(mdoc.docType)
        if (credential.format !in setOf("vc+sd-jwt", "dc+sd-jwt", "sd-jwt-vc")) return emptyList()
        val type = credential.credentialData["vct"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        return try {
            resolvedSdJwtVcTypes().ifEmpty { listOf(type) }
        } catch (cause: IllegalArgumentException) {
            emptyList()
        }
    }

    private suspend fun registryRecords(
        projection: MobileWalletRegistryProjection = MobileWalletRegistryProjection.Full,
    ): List<MobileWalletCredentialRegistryRecord> =
        wallet.streamAllCredentials().mapNotNull { stored ->
            val credential = stored.credential
            if (projection == MobileWalletRegistryProjection.MdocIdentity && credential !is MdocsCredential) {
                return@mapNotNull null
            }
            val registryEntryId = registryEntryId(stored.id)
            if (projection == MobileWalletRegistryProjection.MdocIdentity) {
                // IdentityDocumentServices indexes only identity and type. Do not read metadata,
                // serialize claims, or decode images that the native adapter would discard.
                return@mapNotNull listOf(MobileWalletCredentialRegistryRecord(
                    registryEntryId = registryEntryId,
                    credentialId = stored.id,
                    format = MobileWalletDigitalCredentialFormat.MDOC,
                    type = (credential as MdocsCredential).docType,
                    fields = emptyList(),
                    displayName = "",
                ))
            }
            val types = stored.registryTypes()
            if (types.isEmpty()) return@mapNotNull null
            val metadata = stored.toMetadata()
            val record = when (credential) {
                is MdocsCredential -> {
                    val display = MobileWalletRegistryDisplay.resolve(
                        format = MobileWalletDigitalCredentialFormat.MDOC,
                        type = credential.docType,
                        credentialData = credential.credentialData,
                        storedLabel = metadata.label,
                        metadata = stored.metadata,
                        preferredLocales = preferredLocales,
                    )
                    val cardArt = MobileWalletRegistryIcons.extractCardArt(
                        metadata = stored.metadata,
                        credentialData = credential.credentialData,
                    )
                    MobileWalletCredentialRegistryRecord(
                        registryEntryId = registryEntryId,
                        credentialId = stored.id,
                        format = MobileWalletDigitalCredentialFormat.MDOC,
                        type = credential.docType,
                        fields = credential.mdocRegistryFields(
                            omitByteStrings = projection == MobileWalletRegistryProjection.AndroidPicker,
                        ),
                        displayName = display.title,
                        subtitle = display.subtitle,
                        cardArtImageUris = cardArt.imageUris,
                        cardArtBackgroundColor = cardArt.backgroundColor,
                        cardArtFallbackPng = cardArt.fallbackPng,
                    )
                }
                else -> {
                    val data = credential.credentialData
                    val type = types.first() // Registry types are ordered from the credential to its ancestors.
                    val selectivelyDisclosablePaths = (credential as? SelectivelyDisclosableVerifiableCredential)
                        ?.disclosures
                        .orEmpty()
                        .mapNotNull { disclosure -> disclosure.location?.toRegistryFieldPath() }
                        .toSet()
                    val display = MobileWalletRegistryDisplay.resolve(
                        format = MobileWalletDigitalCredentialFormat.SD_JWT_VC,
                        type = type,
                        credentialData = data,
                        storedLabel = metadata.label,
                        metadata = stored.metadata,
                        preferredLocales = preferredLocales,
                    )
                    val cardArt = MobileWalletRegistryIcons.extractCardArt(
                        metadata = stored.metadata,
                        credentialData = data,
                    )
                    MobileWalletCredentialRegistryRecord(
                        registryEntryId = registryEntryId,
                        credentialId = stored.id,
                        format = MobileWalletDigitalCredentialFormat.SD_JWT_VC,
                        type = type,
                        fields = data
                            .filterKeys { it !in SD_JWT_INFRASTRUCTURE_CLAIMS }
                            .flatMap { (name, value) ->
                                value.flattenRegistryFields(
                                    path = listOf(name),
                                    selectivelyDisclosablePaths = selectivelyDisclosablePaths,
                                )
                            },
                        displayName = display.title,
                        subtitle = display.subtitle,
                        cardArtImageUris = cardArt.imageUris,
                        cardArtBackgroundColor = cardArt.backgroundColor,
                        cardArtFallbackPng = cardArt.fallbackPng,
                    )
                }
            }
            types.map { record.copy(type = it) }
        }.toList().flatten()

    /**
     * Maps an SD-JWT VC claim path onto the object-key path used by registry fields.
     *
     * [flattenRegistryFields] emits an array as one leaf at the path of its containing key, so a
     * disclosure addressing an array index or wildcard is truncated at the first non-key component
     * to name that same leaf. Dropping such a component instead would shorten the path and silently
     * mark a disclosable claim as non-disclosable.
     */
    private fun List<JsonElement>.toRegistryFieldPath(): List<String> =
        takeWhile { it is JsonPrimitive && it.isString }.map { it.jsonPrimitive.content }

    private fun JsonElement.flattenRegistryFields(
        path: List<String>,
        selectivelyDisclosablePaths: Set<List<String>>,
    ): List<MobileWalletCredentialRegistryField> = when (this) {
        is JsonObject -> entries.flatMap { (name, value) ->
            value.flattenRegistryFields(path + name, selectivelyDisclosablePaths)
        }
        else -> listOf(
            MobileWalletCredentialRegistryField(
                path = path,
                valueJson = Json.encodeToString(JsonElement.serializer(), this),
                selectivelyDisclosable = path in selectivelyDisclosablePaths,
            )
        )
    }

    private fun JsonObject.encodeJsonObject(): String =
        Json.encodeToString(JsonObject.serializer(), this)

    private fun JsonElement.displayValue(): String? =
        when (this) {
            is JsonPrimitive -> contentOrNull
            else -> toString()
        }

    private companion object {
        /**
         * SD-JWT VC claims that carry no matchable user data and must never reach a platform registry.
         *
         * `sub` is deliberately absent: it is a subject identifier a verifier may query. `_sd` is
         * already removed while resolving disclosures, but the sibling `_sd_alg` hash-algorithm
         * declaration is not, so it has to be excluded here.
         */
        private val SD_JWT_INFRASTRUCTURE_CLAIMS = setOf(
            "vct", "vct#integrity", "iss", "iat", "nbf", "exp", "cnf", "status", "_sd", "_sd_alg",
        )
    }
}

internal fun WalletPresentResult.toMobilePresentationResult(): MobileWalletPresentationResult =
    verifierResponse?.let { Json.encodeToString(JsonElement.serializer(), it) }.let { responseJson ->
        val responseUrl = getUrl
        val formHtml = formPostHtml
        when {
            responseUrl != null -> {
                require(
                    transmissionSuccess == null &&
                        formHtml == null &&
                        responseJson == null &&
                        redirectTo == null
                ) {
                    "Prepared URL result contains incompatible protocol fields"
                }
                MobileWalletPresentationResult.Prepared.OpenUrl(responseUrl)
            }

            formHtml != null -> {
                require(transmissionSuccess == null && responseJson == null && redirectTo == null) {
                    "Prepared form result contains incompatible protocol fields"
                }
                MobileWalletPresentationResult.Prepared.SubmitForm(formHtml)
            }

            transmissionSuccess == true -> MobileWalletPresentationResult.Transmitted.Succeeded(
                verifierResponseJson = requireNotNull(responseJson) {
                    "Transmitted presentation result is missing the verifier response"
                },
                redirectUrl = redirectTo,
            )

            transmissionSuccess == false -> MobileWalletPresentationResult.Transmitted.Failed(
                verifierResponseJson = requireNotNull(responseJson) {
                    "Failed presentation transmission is missing the verifier response"
                },
            )

            else -> error("Presentation result has no protocol outcome")
        }
    }

internal fun AuthorizationRequest.toMobileRequestInfo(
    preferredLocales: List<String>,
    resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
    responseEncryption: ResponseEncryption.Metadata? = null,
    transactionData: List<MobileWalletTransactionDataItem> = emptyList(),
): MobileWalletPresentationRequestInfo {
    val verifiedClientId = requireNotNull(clientId) {
            "A validated presentation request must contain client_id."
        }
    return MobileWalletPresentationRequestInfo(
        clientId = verifiedClientId,
        verifierMetadata = clientMetadata?.toMobileVerifierMetadata(preferredLocales),
        requestAuthentication = resolvedAuthorizationRequest.toMobileRequestAuthentication(),
        responseUri = responseUri,
        state = state,
        nonce = requireNotNull(nonce) {
            "A validated presentation request must contain nonce."
        },
        responseEncryption = responseEncryption.toMobileResponseEncryption(),
        transactionData = transactionData,
        responseMode = responseMode?.let { mode ->
            Json.encodeToString(OpenID4VPResponseMode.serializer(), mode).trim('"')
        },
    )
}

private fun AuthorizationRequest.toMobileDigitalCredentialRequestInfo(
    preferredLocales: List<String>,
    transactionData: List<MobileWalletTransactionDataItem> = emptyList(),
): MobileWalletDigitalCredentialRequestInfo =
    MobileWalletDigitalCredentialRequestInfo(
        clientId = clientId,
        verifierMetadata = clientMetadata?.toMobileVerifierMetadata(preferredLocales),
        nonce = requireNotNull(nonce) {
            "A validated Digital Credentials request must contain nonce."
        },
        responseMode = responseMode?.let { mode ->
            Json.encodeToString(OpenID4VPResponseMode.serializer(), mode).trim('"')
        },
        transactionData = transactionData,
    )

internal fun AuthorizationRequest.toMobileRequestContext(
    preferredLocales: List<String>,
    resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
): MobileWalletPresentationRequestContext {
    val verifiedClientId = requireNotNull(clientId) {
            "A reportable invalid presentation request must contain client_id."
        }
    return MobileWalletPresentationRequestContext(
        clientId = verifiedClientId,
        verifierMetadata = clientMetadata?.toMobileVerifierMetadata(preferredLocales),
        requestAuthentication = resolvedAuthorizationRequest.toMobileRequestAuthentication(),
        responseUri = responseUri,
        state = state,
        nonce = nonce,
        responseEncryption = null.toMobileResponseEncryption(),
    )
}

internal fun ResolvedAuthorizationRequest.toMobileRequestAuthentication(): MobileWalletRequestAuthentication =
    when (this) {
        is ResolvedAuthorizationRequest.Plain -> MobileWalletRequestAuthentication.Unauthenticated
        is ResolvedAuthorizationRequest.UnsignedRequestObject -> MobileWalletRequestAuthentication.Unauthenticated
        is ResolvedAuthorizationRequest.AuthenticatedRequestObject -> MobileWalletRequestAuthentication.Authenticated(
            compactRequestObject = requestObject,
            algorithm = authentication.algorithm,
            keyId = authentication.keyId,
            clientIdScheme = authentication.clientId.toMobileClientIdScheme(),
        )
    }

private fun ClientId.toMobileClientIdScheme(): MobileWalletClientIdScheme = when (this) {
    is PreRegistered -> MobileWalletClientIdScheme.PRE_REGISTERED
    is RedirectUri -> MobileWalletClientIdScheme.REDIRECT_URI
    is X509SanDns -> MobileWalletClientIdScheme.X509_SAN_DNS
    is X509Hash -> MobileWalletClientIdScheme.X509_HASH
    is DecentralizedIdentifier -> MobileWalletClientIdScheme.DECENTRALIZED_IDENTIFIER
    is VerifierAttestation -> MobileWalletClientIdScheme.VERIFIER_ATTESTATION
    is OpenIdFederation -> MobileWalletClientIdScheme.OPENID_FEDERATION
    is Unsupported -> error("Unsupported client identifier cannot be authenticated: $prefix")
}

internal fun WalletPresentFunctionality2.OID4VPErrorCode.toMobileErrorCode(): MobileWalletPresentationErrorCode = when (this) {
    WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED -> MobileWalletPresentationErrorCode.accessDenied
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST -> MobileWalletPresentationErrorCode.invalidRequest
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_CLIENT -> MobileWalletPresentationErrorCode.invalidClient
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_SCOPE -> MobileWalletPresentationErrorCode.invalidScope
    WalletPresentFunctionality2.OID4VPErrorCode.UNAUTHORIZED_CLIENT -> MobileWalletPresentationErrorCode.unauthorizedClient
    WalletPresentFunctionality2.OID4VPErrorCode.UNSUPPORTED_RESPONSE_TYPE -> MobileWalletPresentationErrorCode.unsupportedResponseType
    WalletPresentFunctionality2.OID4VPErrorCode.SERVER_ERROR -> MobileWalletPresentationErrorCode.serverError
    WalletPresentFunctionality2.OID4VPErrorCode.TEMPORARILY_UNAVAILABLE -> MobileWalletPresentationErrorCode.temporarilyUnavailable
    WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED -> MobileWalletPresentationErrorCode.vpFormatsNotSupported
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST_URI_METHOD -> MobileWalletPresentationErrorCode.invalidRequestUriMethod
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_TRANSACTION_DATA -> MobileWalletPresentationErrorCode.invalidTransactionData
    WalletPresentFunctionality2.OID4VPErrorCode.WALLET_UNAVAILABLE -> MobileWalletPresentationErrorCode.walletUnavailable
}

private fun String.includesWalletInstanceAttestation(): Boolean = this == "wia" || this == "wia_ka"

private fun String.includesKeyAttestation(): Boolean = this == "ka" || this == "wia_ka"

private fun PreparedPresentationReview.toMobileReview() =
    MobileWalletPreparedPresentationReview(credentials.map {
        MobileWalletPresentationCredentialClaims(it.queryId, it.credentialId, it.format, it.claims.toString(), it.wholeCredential,
            it.locations.map { location -> MobileWalletPresentationClaimLocation(
                JsonArray(location.sourcePath).toString(),
                JsonArray(location.receivedPath).toString(), location.sharedBy, location.alwaysCarried, location.isBinary) })
    })

/** Keeps Android picker labels and field presence while excluding CBOR byte strings from value display. */
internal fun MdocsCredential.mdocRegistryFields(omitByteStrings: Boolean): List<MobileWalletCredentialRegistryField> {
    // The generic JSON projection represents both byte strings and arrays as JSON arrays.
    // Use the issuer-signed CBOR types before deciding which values to omit.
    val namespaces = if (omitByteStrings && signed != null) {
        runCatching { document.issuerSigned.namespaces }.getOrNull().orEmpty()
    } else emptyMap()

    return credentialData.filterKeys { it != "docType" }.flatMap { (namespace, value) ->
        val binaryElements = namespaces[namespace]?.entries.orEmpty()
            .mapNotNull { wrapped ->
                wrapped.value.elementIdentifier.takeIf { wrapped.value.elementValue is CborByteString }
            }
            .toSet()
        value.jsonObject.map { (element, elementValue) ->
            MobileWalletCredentialRegistryField(
                path = listOf(namespace, element),
                valueJson = Json.encodeToString(
                    JsonElement.serializer(), if (element in binaryElements) JsonNull else elementValue,
                ),
                selectivelyDisclosable = true,
            )
        }
    }
}

/** Reuse a decoded scalar for the wallet lifetime only on platforms where that reduces memory pressure. */
internal expect fun walletDisclosureReader(): SdJwtDisclosureReader?
