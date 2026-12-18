package id.walt.wallet2.mobile

import app.cash.sqldelight.db.SqlDriver
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.did.dids.Crypto2DidService
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportFactory
import id.walt.wallet2.data.WalletDidIndex
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.mobile.credentials.StatusMaintenanceEnrollmentStore
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.UnavailableCredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.identity.WalletDidSupport
import id.walt.wallet2.mobile.identity.SigningIdentityManager
import id.walt.wallet2.mobile.identity.toKeySpec
import id.walt.wallet2.mobile.presentation.NativeScaPresentationAuthorizer
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.walt.wallet2.persistence.keys.WalletKeyCreationRequest
import id.walt.wallet2.persistence.keys.WalletKeyRequirements
import id.walt.wallet2.mobile.migration.WalletMigration
import id.walt.wallet2.persistence.stores.SqlDelightDidStore
import id.walt.wallet2.persistence.stores.SqlDelightIssuanceSessionStore
import id.walt.wallet2.persistence.stores.SqlDelightKeyStore
import io.ktor.client.HttpClient
import kotlin.uuid.Uuid
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Keep release files and all SQLite sidecars separate from preview installations.
internal fun walletDatabaseName(walletId: String): String = "wallet-$walletId"

internal suspend fun openEncryptedSqlDelightWallet(
    config: WalletConfiguration,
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
    registry: CredentialRegistry = config.digitalCredentials.resolveRegistry { UnavailableCredentialRegistry },
    registrationProjection: RegistryProjection = RegistryProjection.Full,
    maintenanceLocation: (databaseName: String) -> String? = { null },
    databaseLocation: String? = null,
    keyNamespace: String = config.walletId,
): Wallet {
    // Resolver state belongs to this process, including when all wallet keys already exist.
    WalletDidSupport.ensureInitialized()
    val databaseName = walletDatabaseName(config.walletId)
    val databaseKeyProvider = when (val databaseKeySource = config.persistence.databaseKeySource) {
        is DatabaseKeySource.Managed -> managedDatabaseKeyProvider
        is DatabaseKeySource.Provided -> databaseKeySource.provider
    }
    val overrides = WalletStoreOverrides(config)
    val location = databaseLocation ?: databaseName
    val writer = WalletWriter(location, databaseLocation?.let { "$it.writer" })
    val lease = WalletStorageLease(location, keyNamespace, overrides, writer)
    suspend fun open(owner: WalletStorageLease?): Wallet {
        val encryptionKey = databaseKeyProvider.getOrCreateKey(config.walletId, databaseName)
        // An app-provided key source may complete normally after its caller has cancelled.
        currentCoroutineContext().ensureActive()
        val driver = openEncryptedDriver(
            databaseName,
            encryptionKey,
            config.persistence.databaseKeySource is DatabaseKeySource.Managed,
            config.walletId,
        )
        val opened = try {
            currentCoroutineContext().ensureActive()
            openSqlDelightWallet(
                config = config,
                db = WalletPersistenceDatabase(driver),
                historyKey = encryptionKey.material,
                overrides = overrides,
                keyProvider = platformKeyProvider,
                registry = registry,
                registrationProjection = registrationProjection,
                proximityTransportFactory = proximityTransportFactory,
                proximityNfcHostPlatformAdapter = proximityNfcHostPlatformAdapter,
                proximityWifiAwareTransportFactory = proximityWifiAwareTransportFactory,
                maintenanceLocation = { maintenanceLocation(databaseName) },
                persistenceOwner = WalletPersistenceOwner(driver::close, { open(null) }, owner),
                deleteLocalPersistence = {
                    deleteDatabase(databaseName)
                    databaseKeyProvider.deleteKey(config.walletId, databaseName)
                },
            )
        } catch (failure: Throwable) {
            try { driver.close() } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
            throw failure
        }
        // Reopening a closed handle for erasure must never replay a pending import.
        if (owner != null) try {
            opened.recoverMigration()
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try { opened.close() } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
            }
            throw failure
        }
        return opened
    }
    lease.open()
    return try {
        open(lease)
    } catch (failure: Throwable) {
        withContext(NonCancellable) { lease.close() }
        throw failure
    }
}

internal fun openSqlDelightWallet(
    config: WalletConfiguration,
    db: WalletPersistenceDatabase,
    historyKey: ByteArray,
    keyProvider: PlatformManagedKeyProvider,
    overrides: WalletStoreOverrides = WalletStoreOverrides(config),
    issuanceHttpClient: HttpClient? = null,
    proximityTransportFactory: BleProximityTransportFactory? = null,
    proximityNfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
    proximityWifiAwareTransportFactory: WifiAwareProximityTransportFactory? = null,
    didService: Crypto2DidService = Crypto2DidService,
    deleteLocalPersistence: suspend () -> Unit,
    maintenanceLocation: () -> String? = { null },
    persistenceOwner: WalletPersistenceOwner? = null,
    registry: CredentialRegistry = config.digitalCredentials.resolveRegistry { UnavailableCredentialRegistry },
    registrationProjection: RegistryProjection = RegistryProjection.Full,
): Wallet {
    val queries = db.walletPersistenceQueries
    val managedStatus = config.persistence.databaseKeySource == DatabaseKeySource.Managed && overrides.credentials == null
    val history = id.walt.wallet2.mobile.history.SqlWalletHistory(queries, config.walletId, historyKey, config.preferredLocales)
    val auditedKeys = id.walt.wallet2.mobile.history.AuditedKeyProvider(keyProvider, history)
    val keyStore = SqlDelightKeyStore(auditedKeys, queries, config.walletId)
    val writer = persistenceOwner?.storageLease?.writer ?: WalletWriter(db)
    val migration = WalletMigration(queries, overrides.credentials, config.issuance.migrationProfiles, config.issuance.receiptTrust, writer, history)
    val didStore = overrides.dids?.let { delegate ->
        object : WalletDidStore by delegate, WalletDidIndex {
            override suspend fun listDidStrings(): List<String> = delegate.didsForErasure()

            override suspend fun getDefaultDid(): String? =
                queries.selectActiveIdentity(config.walletId).executeAsOneOrNull()?.did
        }
    } ?: SqlDelightDidStore(queries, config.walletId)
    val issuanceSessionStore = SqlDelightIssuanceSessionStore(queries)
    return Wallet(
        scaAuthorizer = NativeScaPresentationAuthorizer(auditedKeys, history),
        walletId = config.walletId,
        createSigningIdentityManager = { lifecycle, onActive ->
            SigningIdentityManager(
                config.walletId, config.signingIdentity, config.keyAuthorization.policy, config.keyAuthorization.prompt,
                keyStore, didStore, auditedKeys, queries, didService, onActive, lifecycle,
                writer,
            )
        },
        keyStore = keyStore,
        didStore = didStore,
        automaticHolderDid = if (config.signingIdentity.enableHolderDid) {
            { queries.selectActiveIdentity(config.walletId).executeAsOneOrNull()?.did }
        } else null,
        managedCredentialStatus = managedStatus,
        statusMaintenance = StatusMaintenanceEnrollmentStore(config.walletId, queries) {
            if (managedStatus) maintenanceLocation() else null
        },
        credentialStore = migration.credentials,
        receiptKey = {
            val receiptId = "wallet_receipt_" + id.walt.wallet2.mobile.migration.migrationDigest(config.walletId)
            keyStore.getCrypto2Key(receiptId, setOf(KeyUsage.SIGN)) ?: keyStore.generateKey(WalletKeyCreationRequest(
                id = KeyId(receiptId),
                requirements = WalletKeyRequirements(
                    spec = id.walt.crypto2.keys.KeySpec.Ec(id.walt.crypto2.keys.EcCurve.P256),
                    usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
                    protection = id.walt.wallet2.persistence.keys.WalletKeyProtection.NativeStorage,
                ),
                prompt = config.keyAuthorization.prompt,
            ))
        },
        migrationStore = migration,
        issuanceSessionStore = issuanceSessionStore,
        issuanceHttpClient = issuanceHttpClient,
        runKeyUseAuthorizationPreflight = { keyType, policy ->
            keyStore.preflight(
                WalletKeyRequirements(
                    spec = keyType.toKeySpec(),
                    usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
                    authorizationPolicy = policy,
                )
            )
        },
        defaultKeyUseAuthorizationPolicy = config.keyAuthorization.policy,
        generateAndPersistHolderKey = { keyType, policy ->
            keyStore.generateKey(WalletKeyCreationRequest(
                id = KeyId("wallet_holder_${Uuid.random()}"),
                requirements = WalletKeyRequirements(keyType.toKeySpec(), setOf(KeyUsage.SIGN, KeyUsage.VERIFY), policy),
                prompt = config.keyAuthorization.prompt,
            ))
        },
        attestationConfig = config.issuance.attestation,
        keyAttestation = config.issuance.keyAttestation,
        walletProvider = config.issuance.walletProvider,
        preferredLocales = config.preferredLocales,
        receiptTrust = config.issuance.receiptTrust,
        developmentHttpOrigins = config.issuance.developmentHttpOrigins.toSet(),
        presentation = config.presentation,
        credentialIssuerMetadataTrustResolver = config.issuance.metadataTrustResolver,
        credentialRegistry = registry,
        registrationProjection = registrationProjection,
        onDigitalCredentialRegistryChanged = config.digitalCredentials.onRegistrationChanged,
        annexCReaderPolicy = config.digitalCredentials.annexCReaderPolicy,
        proximityTransportFactory = proximityTransportFactory,
        proximityNfcHostPlatformAdapter = proximityNfcHostPlatformAdapter,
        proximityWifiAwareTransportFactory = proximityWifiAwareTransportFactory,
        persistenceOwner = persistenceOwner,
        deleteLocalPersistence = deleteLocalPersistence,
    )
}

/** Resources allocated by the platform factory. A closed wallet reopens storage only for explicit erasure. */
internal class WalletPersistenceOwner(
    val close: () -> Unit,
    val openForDeletion: suspend () -> Wallet,
    val storageLease: WalletStorageLease? = null,
)
