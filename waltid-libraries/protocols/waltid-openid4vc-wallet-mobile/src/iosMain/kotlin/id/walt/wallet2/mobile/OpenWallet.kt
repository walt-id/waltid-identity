package id.walt.wallet2.mobile

import id.walt.mdoc.proximity.mobile.IosBleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.IosWifiAwareProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.wallet2.mobile.digitalcredentials.IosIdentityDocumentRegistry
import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.persistence.encryption.IosDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.keys.IosPlatformKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory

/**
 * Opens persistent storage, initializing it on first use. Reopen with the same wallet ID, storage and key.
 * The caller owns the handle and must finish active work before calling [Wallet.close].
 * Opening can fail if storage is unavailable or the configured key cannot unlock the database.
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
    val driverFactory = DriverFactory().apply {
        sharedAccess?.let { useAppGroup(it.appGroupIdentifier) }
    }
    val registry = config.digitalCredentials.resolveRegistry {
        IosIdentityDocumentRegistry(
            appGroupIdentifier = sharedAccess?.appGroupIdentifier,
            walletId = config.walletId,
        )
    }
    return openEncryptedSqlDelightWallet(
        config = config,
        databaseLocation = "${sharedAccess?.appGroupIdentifier.orEmpty()}/wallet_${config.walletId}.db",
        keyNamespace = "${sharedAccess?.keychainAccessGroup.orEmpty()}/${config.walletId}",
        registry = registry,
        registrationProjection = if (registry is IosIdentityDocumentRegistry) {
            RegistryProjection.MdocIdentity
        } else RegistryProjection.Full,
        managedDatabaseKeyProvider = IosDatabaseEncryptionKeyProvider(sharedAccess?.keychainAccessGroup),
        // Signum's IosKeychainProvider does not expose kSecAttrAccessGroup, so signing keys land
        // in the app's default access group — the first `keychain-access-groups` entitlement entry.
        // Cross-process sharing is configured there, not here; see WalletAppGroupAccess.
        platformKeyProvider = IosPlatformKeyProvider(),
        proximityTransportFactory = IosBleProximityTransportFactory(),
        proximityNfcHostPlatformAdapter = nfcHostPlatformAdapter,
        proximityWifiAwareTransportFactory = IosWifiAwareProximityTransportFactory(),
        openEncryptedDriver = driverFactory::createEncryptedDriver,
        deleteDatabase = driverFactory::deleteDatabase,
        maintenanceLocation = { driverFactory.existingLocation() },
    )
}
