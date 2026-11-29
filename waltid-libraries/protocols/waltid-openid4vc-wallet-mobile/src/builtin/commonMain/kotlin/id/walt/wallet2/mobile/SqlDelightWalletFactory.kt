package id.walt.wallet2.mobile

import app.cash.sqldelight.db.SqlDriver
import id.walt.did.dids.Crypto2DidService
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportFactory
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.mobile.credentials.StatusMaintenanceEnrollmentStore
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.UnavailableCredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.identity.WalletDidSupport
import id.walt.wallet2.mobile.identity.SqlSigningIdentityJournal
import id.walt.wallet2.mobile.history.SqlWalletHistory
import id.walt.wallet2.mobile.migration.SqlMigrationStorage
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.walt.wallet2.persistence.stores.SqlDelightCredentialStore
import id.walt.wallet2.persistence.stores.SqlDelightDidStore
import id.walt.wallet2.persistence.stores.SqlDelightIssuanceSessionStore
import id.walt.wallet2.persistence.stores.SqlDelightKeyStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
    existingManagedKey: ((walletId: String, databaseName: String) -> DatabaseEncryptionKey?)? = null,
    databaseExists: (databaseName: String) -> Boolean = { false },
    registry: CredentialRegistry = config.digitalCredentials.registry ?: UnavailableCredentialRegistry,
    registrationProjection: RegistryProjection = RegistryProjection.Full,
    maintenanceLocation: (databaseName: String) -> String? = { null },
    databaseLocation: String = "wallet_${config.walletId}",
    keyNamespace: String = config.walletId,
): Wallet {
    // Resolver state belongs to this process, including when all wallet keys already exist.
    WalletDidSupport.ensureInitialized()
    val persistence = config.persistence as id.walt.wallet2.mobile.persistence.WalletPersistence.BuiltIn
    val databaseName = "wallet_${config.walletId}"
    val databaseKeyProvider = when (val databaseKeySource = persistence.databaseKeySource) {
        is DatabaseKeySource.Managed -> managedDatabaseKeyProvider
        is DatabaseKeySource.Provided -> databaseKeySource.provider
    }
    val lease = WalletStorageLease(databaseLocation, keyNamespace,
        listOfNotNull(persistence.credentialStore, persistence.didStore))
    suspend fun open(owner: WalletStorageLease?): Wallet {
        val encryptionKey = if (persistence.databaseKeySource == DatabaseKeySource.Managed &&
            existingManagedKey != null && databaseExists(databaseName)) {
            existingManagedKey(config.walletId, databaseName)
                ?: throw id.walt.wallet2.persistence.encryption.WalletPersistenceException.DatabaseKeyMissing(config.walletId)
        } else {
            databaseKeyProvider.getOrCreateKey(config.walletId, databaseName)
        }
        // An app-provided key source may complete normally after its caller has cancelled.
        currentCoroutineContext().ensureActive()
        val driver = openEncryptedDriver(
            databaseName,
            encryptionKey,
            persistence.databaseKeySource is DatabaseKeySource.Managed,
            config.walletId,
        )
        return try {
            currentCoroutineContext().ensureActive()
            openSqlDelightWallet(
                config = config,
                db = WalletPersistenceDatabase(driver),
                historyKey = encryptionKey.material,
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
            ).also { it.recoverMigration() }
        } catch (failure: Throwable) {
            try { driver.close() } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
            throw failure
        }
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
    proximityTransportFactory: BleProximityTransportFactory? = null,
    proximityNfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
    proximityWifiAwareTransportFactory: WifiAwareProximityTransportFactory? = null,
    didService: Crypto2DidService = Crypto2DidService,
    deleteLocalPersistence: suspend () -> Unit,
    maintenanceLocation: () -> String? = { null },
    persistenceOwner: WalletPersistenceOwner? = null,
    registry: CredentialRegistry = config.digitalCredentials.registry ?: UnavailableCredentialRegistry,
    registrationProjection: RegistryProjection = RegistryProjection.Full,
): Wallet {
    val persistence = config.persistence as id.walt.wallet2.mobile.persistence.WalletPersistence.BuiltIn
    val queries = db.walletPersistenceQueries
    val managedStatus = persistence.databaseKeySource == DatabaseKeySource.Managed && persistence.credentialStore == null
    val history = SqlWalletHistory(queries, config.walletId, historyKey)
    val auditedKeys = id.walt.wallet2.mobile.history.AuditedKeyProvider(keyProvider, history)
    val keyStore = SqlDelightKeyStore(auditedKeys, queries, config.walletId)
    val credentialStore = persistence.credentialStore ?: SqlDelightCredentialStore(queries)
    val didStore = persistence.didStore?.let { delegate ->
        object : WalletDidStore by delegate {
            override suspend fun getDefaultDid(): String? =
                queries.selectActiveIdentity(config.walletId).executeAsOneOrNull()?.did
        }
    } ?: SqlDelightDidStore(queries, config.walletId)
    val issuanceSessionStore = SqlDelightIssuanceSessionStore(queries)
    return openPersistentWallet(config, auditedKeys, keyStore, didStore, SqlSigningIdentityJournal(config.walletId, queries),
        credentialStore, issuanceSessionStore, SqlMigrationStorage(queries, credentialStore, history), managedStatus,
        StatusMaintenanceEnrollmentStore(config.walletId, queries) { if (managedStatus) maintenanceLocation() else null },
        didService, registry, registrationProjection, proximityTransportFactory, proximityNfcHostPlatformAdapter,
        proximityWifiAwareTransportFactory, persistenceOwner, deleteLocalPersistence)
}
