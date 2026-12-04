@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import id.walt.mdoc.readertrust.MdocReaderAuthenticationTrustEvaluator
import id.walt.mdoc.readertrust.ReaderTrustEvaluator
import id.walt.crypto2.keys.KeyId
import id.walt.wallet2.persistence.keys.WalletKeyCreationRequest
import kotlin.uuid.Uuid
import id.walt.crypto2.keys.KeyUsage
import id.walt.did.dids.Crypto2DidService
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.persistence.keys.KeyUseAuthorizationPrompt
import id.walt.wallet2.persistence.keys.WalletKeyRequirements
import id.walt.wallet2.persistence.stores.SqlDelightKeyStore
import id.walt.wallet2.persistence.stores.SqlDelightCredentialStore
import id.walt.wallet2.persistence.stores.SqlDelightDidStore
import id.walt.wallet2.persistence.stores.SqlDelightIssuanceSessionStore
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportFactory
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import kotlinx.serialization.ExperimentalSerializationApi

/**
 * Configuration for creating a [MobileWallet].
 *
 * @property walletId Stable wallet identifier used for database naming and persisted wallet state.
 * @property defaultKeyUseAuthorizationPolicy Authorization policy used for newly created keys.
 * The policy never changes an existing persisted key.
 * @property keyUseAuthorizationPrompt Prompt text used for protected signing operations.
 * @property attestationConfig Optional client-attestation configuration for issuer deployments that require it.
 * @property persistence Persistence mode used for wallet-local state.
 * @property onEvent Optional callback for observing wallet issuance and presentation session events.
 * @property preferredLocales Ordered BCP 47 locale preferences used for progressive language-tag lookup.
 * Display metadata falls back to an unlocalized entry and then the first entry. Payment consent instead
 * requires a complete catalogue in a preferred exact or base language and blocks when none matches.
 * @property transactionDataProfiles Transaction data profiles this mobile wallet accepts in OpenID4VP requests.
 * @property credentialIssuerMetadataTrustResolver Optional trust boundary for signed Credential Issuer Metadata.
 * When absent, signed metadata is neither requested nor accepted.
 * @property credentialRegistry Platform metadata registry. Platform factories install their native default when omitted.
 * @property readerTrustEvaluator Application trust policy for verified ISO 18013-7 Annex C reader authentication.
 * @property crossProcessAccess Optional shared-container/keychain configuration for provider extensions.
 * @property onDigitalCredentialRegistryChanged Called after a credential-set mutation republishes
 * platform registration metadata. Failures do not roll back the committed wallet mutation.
 */
public data class MobileWalletConfig(
    public val walletId: String = "default",
    public val attestationConfig: WalletAttestationConfig? = null,
    /** Enterprise Wallet Provider. When set, issuance uses it for WIA and KA. */
    public val walletProvider: WalletProviderConfig? = null,
    public val persistence: MobileWalletPersistence = MobileWalletPersistence(),
    public val onEvent: suspend (MobileWalletEvent) -> Unit = {},
    public val preferredLocales: List<String> = emptyList(),
    public val transactionDataProfiles: List<MobileWalletTransactionDataProfile> = emptyList(),
    /** Independent verification keys for issuers whose SD-JWT payment consent this wallet accepts. */
    public val paymentCredentialIssuers: List<id.walt.wallet2.consent.PaymentCredentialIssuer> = emptyList(),
    public val credentialIssuerMetadataTrustResolver: CredentialIssuerMetadataTrustResolver? = null,
    public val credentialRegistry: MobileWalletCredentialRegistry = UnavailableMobileWalletCredentialRegistry,
    public val readerTrustEvaluator: ReaderTrustEvaluator = MdocReaderAuthenticationTrustEvaluator,
    public val crossProcessAccess: MobileWalletCrossProcessAccess? = null,
    public val onDigitalCredentialRegistryChanged: suspend () -> Unit = {},
    public val defaultKeyUseAuthorizationPolicy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.BiometricCurrentSet,
    public val keyUseAuthorizationPrompt: KeyUseAuthorizationPrompt = KeyUseAuthorizationPrompt(),
    /** Signing identity lifecycle and opt-in recovery integrations. */
    public val signingIdentity: id.walt.wallet2.mobile.identity.SigningIdentityConfiguration = id.walt.wallet2.mobile.identity.SigningIdentityConfiguration(),
)

/**
 * Cross-process wallet access required by native document-provider extensions.
 *
 * @property appGroupIdentifier Apple App Group used to share wallet state with the extension.
 * @property keychainAccessGroup Keychain access group shared by the app and extension.
 */
public data class MobileWalletCrossProcessAccess(
    public val appGroupIdentifier: String,
    public val keychainAccessGroup: String,
)

/**
 * Transaction data profile accepted by the mobile wallet.
 *
 * Wallet apps should keep this list aligned with the ecosystem or service they trust.
 * Requests containing transaction data with a type outside this list are rejected before
 * the user can submit a presentation.
 *
 * @property type Collision-resistant OpenID4VP `transaction_data.type` value.
 * @property displayName Human-readable label for consent UI.
 * @property fields Supported transaction type-specific fields.
 */
public data class MobileWalletTransactionDataProfile(
    public val type: String,
    public val displayName: String = type,
    public val fields: List<String> = emptyList(),
)

internal fun List<MobileWalletTransactionDataProfile>.toTransactionDataTypeRegistry(): TransactionDataTypeRegistry =
    TransactionDataTypeRegistry(map { it.type }.toSet())

/**
 * Wallet-local persistence configuration.
 *
 * @property databaseKey Owner of the SQLCipher key used for the encrypted local wallet database.
 * @property credentialStore Optional credential-store override. `null` uses the encrypted SQLDelight store.
 * @property didStore Optional DID-store override. `null` uses the encrypted SQLDelight store.
 */
public data class MobileWalletPersistence(
    public val databaseKey: MobileWalletDatabaseKey = MobileWalletDatabaseKey.Managed,
    public val credentialStore: WalletCredentialStore? = null,
    public val didStore: WalletDidStore? = null,
)

/**
 * Selects who owns the encrypted wallet database key.
 */
public sealed interface MobileWalletDatabaseKey {
    /**
     * Uses platform-protected storage to create, load, and delete the database key.
     */
    public data object Managed : MobileWalletDatabaseKey

    /**
     * Uses key material supplied by application code.
     *
     * @property provider Provider that returns SQLCipher key material for this wallet database.
     */
    public data class Provided(
        public val provider: DatabaseEncryptionKeyProvider,
    ) : MobileWalletDatabaseKey
}

/**
 * Platform factory that wires [MobileWallet] to Android or iOS storage and key infrastructure.
 */
public expect class MobileWalletFactory {
    /**
     * Creates a mobile wallet instance for the current platform.
     *
     * @param config Wallet configuration. Defaults use the stable `default` wallet identifier and P-256 key material.
     */
    public suspend fun create(config: MobileWalletConfig = MobileWalletConfig()): MobileWallet

    /**
     * Creates a mobile wallet with explicit verifier client-ID trust configuration.
     *
     * Pin X.509 trust anchors on [ClientIdTrustConfiguration.x509TrustAnchors] to allow OpenID4VP
     * `x509_san_dns` and `x509_hash` clients. An empty list fails those prefixes closed.
     * `decentralized_identifier` clients still authenticate through DID resolution.
     *
     * Consuming apps pin their own CAs. walt.id Verifier2's `verifier-service.conf` publishes a demo
     * `x5c` for `x509_san_dns:verifier.example.com` that wallets can copy as a starting PEM.
     */
    public suspend fun create(
        config: MobileWalletConfig,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
    ): MobileWallet

    /**
     * Opens the local wallet before its provider is chosen. Leave [MobileWalletConfig.walletProvider]
     * unset when using this overload. Local discovery, listing deferred receipts and deletion do not
     * resolve the source. Complete setup before starting or continuing issuance.
     *
     * [walletProviderSource] runs synchronously. Return a connection or null for explicit opt-out.
     * The wallet retains that decision, including opt-out, for its lifetime. Throw if setup is
     * incomplete or unavailable so the next attempt can retry. Reopen to change destinations.
     * Supply a request-time credential through [WalletProviderConnection.bearerToken] for rotation.
     * Activation happens only when an attestation is requested.
     */
    public suspend fun create(
        config: MobileWalletConfig,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        walletProviderSource: () -> WalletProviderConnection?,
    ): MobileWallet

}

internal suspend fun createEncryptedSqlDelightMobileWallet(
    config: MobileWalletConfig,
    clientIdTrustConfiguration: ClientIdTrustConfiguration,
    managedDatabaseKeyProvider: DatabaseEncryptionKeyProvider,
    platformKeyProvider: PlatformManagedKeyProvider,
    proximityTransportFactory: BleProximityTransportFactory,
    proximityNfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
    proximityWifiAwareTransportFactory: WifiAwareProximityTransportFactory? = null,
    openEncryptedDriver: (
        databaseName: String,
        encryptionKey: DatabaseEncryptionKey,
        isDeviceLocal: Boolean,
        walletId: String,
    ) -> SqlDriver,
    deleteDatabase: (databaseName: String) -> Unit,
    maintenanceLocation: (databaseName: String) -> String? = { null },
    registrationProjection: MobileWalletRegistryProjection = MobileWalletRegistryProjection.Full,
    walletProviderSource: (() -> WalletProviderConnection?)? = null,
): MobileWallet {
    require(walletProviderSource == null || config.walletProvider == null) { "Supply one wallet provider configuration source" }
    // Resolver state belongs to this process, including when all wallet keys already exist.
    MobileDidSupport.ensureInitialized()
    val databaseName = "wallet_${config.walletId}"
    val databaseKeyProvider = when (val databaseKey = config.persistence.databaseKey) {
        is MobileWalletDatabaseKey.Managed -> managedDatabaseKeyProvider
        is MobileWalletDatabaseKey.Provided -> databaseKey.provider
    }
    suspend fun openDriver() = openEncryptedDriver(
        databaseName,
        databaseKeyProvider.getOrCreateKey(config.walletId, databaseName),
        config.persistence.databaseKey is MobileWalletDatabaseKey.Managed,
        config.walletId,
    )
    val driver = OwnedWalletDriver(openDriver(), ::openDriver)
    return try {
        // Required-DID databases may also contain implicit holder bindings.
        val supportsOptionalDid = driver.executeQuery(
            identifier = null,
            sql = """SELECT 1 FROM pragma_table_info('wallet_active_identity') WHERE name = 'did' AND "notnull" = 0""",
            mapper = { QueryResult.Value(it.next().value) },
            parameters = 0,
        ).value
        check(supportsOptionalDid) {
            "This wallet database predates optional holder DIDs. Open a fresh wallet with a different wallet ID."
        }
        val db = WalletPersistenceDatabase(driver)

        createSqlDelightMobileWallet(
            config = config,
            clientIdTrustConfiguration = clientIdTrustConfiguration,
            db = db,
            walletProviderSource = walletProviderSource,
            maintenanceLocation = { maintenanceLocation(databaseName) },
            keyProvider = platformKeyProvider,
            registrationProjection = registrationProjection,
            proximityTransportFactory = proximityTransportFactory,
            proximityNfcHostPlatformAdapter = proximityNfcHostPlatformAdapter,
            proximityWifiAwareTransportFactory = proximityWifiAwareTransportFactory,
            closePersistence = driver::close,
            preparePersistenceForDeletion = driver::openForDeletion,
            deleteLocalPersistence = {
                deleteDatabase(databaseName)
                databaseKeyProvider.deleteKey(config.walletId, databaseName)
            },
        )
    } catch (cause: Throwable) {
        driver.close()
        throw cause
    }
}

internal fun createSqlDelightMobileWallet(
    config: MobileWalletConfig,
    clientIdTrustConfiguration: ClientIdTrustConfiguration,
    db: WalletPersistenceDatabase,
    keyProvider: PlatformManagedKeyProvider,
    proximityTransportFactory: BleProximityTransportFactory? = null,
    proximityNfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
    proximityWifiAwareTransportFactory: WifiAwareProximityTransportFactory? = null,
    didService: Crypto2DidService = Crypto2DidService,
    deleteLocalPersistence: suspend () -> Unit,
    closePersistence: () -> Unit = {},
    preparePersistenceForDeletion: suspend () -> Unit = {},
    registrationProjection: MobileWalletRegistryProjection = MobileWalletRegistryProjection.Full,
    maintenanceLocation: () -> String? = { null },
    walletProviderSource: (() -> WalletProviderConnection?)? = null,
): MobileWallet {
    val queries = db.walletPersistenceQueries
    val keyStore = SqlDelightKeyStore(keyProvider, queries, config.walletId)
    val credentialStore = config.persistence.credentialStore ?: SqlDelightCredentialStore(queries)
    val managedStatus = config.persistence.databaseKey == MobileWalletDatabaseKey.Managed && config.persistence.credentialStore == null
    val didStore = config.persistence.didStore ?: SqlDelightDidStore(queries, config.walletId)
    val issuanceSessionStore = SqlDelightIssuanceSessionStore(queries)
    return MobileWallet(
        scaAuthorizer = NativeScaPresentationAuthorizer(keyProvider),
        walletId = config.walletId,
        createSigningIdentityManager = { lifecycle, onActive ->
            id.walt.wallet2.mobile.identity.SigningIdentityManager(
                config.walletId, config.signingIdentity, config.defaultKeyUseAuthorizationPolicy, config.keyUseAuthorizationPrompt,
                keyStore, didStore, keyProvider, queries, didService, onActive, lifecycle,
            )
        },
        keyStore = keyStore,
        didStore = didStore,
        automaticHolderDid = if (config.signingIdentity.enableHolderDid) {
            { queries.selectActiveIdentity(config.walletId).executeAsOneOrNull()?.did }
        } else null,
        credentialStore = credentialStore,
        managedCredentialStatus = managedStatus,
        statusMaintenance = StatusMaintenanceEnrollmentStore(config.walletId, queries) {
            if (managedStatus) maintenanceLocation() else null
        },
        issuanceSessionStore = issuanceSessionStore,
        runKeyUseAuthorizationPreflight = { keyType, policy ->
            keyStore.preflight(
                WalletKeyRequirements(
                    spec = keyType.toKeySpec(),
                    usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
                    authorizationPolicy = policy,
                )
            )
        },
        defaultKeyUseAuthorizationPolicy = config.defaultKeyUseAuthorizationPolicy,
        generateAndPersistHolderKey = { keyType, policy ->
            keyStore.generateKey(WalletKeyCreationRequest(
                id = KeyId("wallet_holder_${Uuid.random()}"),
                requirements = WalletKeyRequirements(keyType.toKeySpec(), setOf(KeyUsage.SIGN, KeyUsage.VERIFY), policy),
                prompt = config.keyUseAuthorizationPrompt,
            ))
        },
        attestationConfig = config.attestationConfig,
        walletProviderConfig = config.walletProvider,
        walletProviderSource = walletProviderSource,
        preferredLocales = config.preferredLocales,
        transactionDataProfiles = config.transactionDataProfiles,
        paymentCredentialIssuers = config.paymentCredentialIssuers,
        clientIdTrustConfiguration = clientIdTrustConfiguration,
        credentialIssuerMetadataTrustResolver = config.credentialIssuerMetadataTrustResolver,
        onEvent = config.onEvent,
        credentialRegistry = config.credentialRegistry,
        registrationProjection = registrationProjection,
        onDigitalCredentialRegistryChanged = config.onDigitalCredentialRegistryChanged,
        readerTrustEvaluator = config.readerTrustEvaluator,
        proximityTransportFactory = proximityTransportFactory,
        proximityNfcHostPlatformAdapter = proximityNfcHostPlatformAdapter,
        proximityWifiAwareTransportFactory = proximityWifiAwareTransportFactory,
        deleteLocalPersistence = deleteLocalPersistence,
        closePersistence = closePersistence,
        preparePersistenceForDeletion = preparePersistenceForDeletion,
    )
}
