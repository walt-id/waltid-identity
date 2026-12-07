package id.walt.wallet2.mobile

import id.walt.mdoc.proximity.mobile.IosBleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.wallet2.mobile.digitalcredentials.IosIdentityDocumentRegistry
import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.persistence.keys.IosPlatformKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory

/**
 * Opens persistent storage, initializing it on first use. Reopen with the same wallet ID, storage and key.
 * System picker registration is off by default. Select a registry before opening to enable it.
 * The caller owns the handle and must finish active work before calling [Wallet.close].
 * Opening can fail if storage is unavailable or the configured key cannot unlock the database.
 * Managed database keys are scoped to the app sandbox or the configured App Group. Sandbox
 * items use the app's default Keychain access group, which other entitled apps may share.
 * Earlier unscoped Keychain records cannot be assigned safely. Keep the original installation
 * to access that data and choose a new wallet ID for a fresh wallet.
 *
 * @param config Wallet identity, persistence and feature settings. Cross-process access uses the App Group
 * and Keychain group in the digital credential configuration.
 * @param nfcHostPlatformAdapter Optional host integration for NFC engagement.
 */
public suspend fun Wallet.Companion.open(
    config: WalletConfiguration = WalletConfiguration(),
    nfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
): Wallet {
    val sharedAccess = config.digitalCredentials.crossProcessAccess
    val driverFactory = DriverFactory(sharedAccess?.appGroupIdentifier)
    val registry = config.digitalCredentials.resolveRegistry {
        IosIdentityDocumentRegistry(
            appGroupIdentifier = sharedAccess?.appGroupIdentifier,
            walletId = config.walletId,
        )
    }
    return openEncryptedSqlDelightWallet(
        config = config,
        databaseLocation = driverFactory.databasePath(config.walletId, "wallet_${config.walletId}"),
        keyNamespace = "${sharedAccess?.keychainAccessGroup.orEmpty()}/${config.walletId}",
        registry = registry,
        registrationProjection = if (registry is IosIdentityDocumentRegistry) {
            RegistryProjection.MdocIdentity
        } else RegistryProjection.Full,
        managedDatabaseKeyProvider = driverFactory.managedKeyProvider(sharedAccess?.keychainAccessGroup),
        // Signum's IosKeychainProvider does not expose kSecAttrAccessGroup, so signing keys land
        // in the app's default access group — the first `keychain-access-groups` entitlement entry.
        // Cross-process sharing is configured there, not here; see WalletAppGroupAccess.
        platformKeyProvider = IosPlatformKeyProvider(),
        proximityTransportFactory = IosBleProximityTransportFactory(),
        proximityNfcHostPlatformAdapter = nfcHostPlatformAdapter,
        // Public iOS APIs cannot implement transaction-derived Wi-Fi Aware discovery.
        openEncryptedDriver = driverFactory::createEncryptedDriver,
        deleteDatabase = driverFactory::deleteDatabase,
        maintenanceLocation = { driverFactory.existingLocation() },
    )
}
