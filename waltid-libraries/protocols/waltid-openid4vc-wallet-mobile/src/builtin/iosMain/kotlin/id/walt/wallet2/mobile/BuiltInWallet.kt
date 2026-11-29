package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import id.walt.wallet2.persistence.encryption.IosDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory

internal suspend fun openBuiltInWallet(config: WalletConfiguration, platform: WalletPlatformServices, sharedAccess: WalletAppGroupAccess?): Wallet {
    val driver = DriverFactory().apply { sharedAccess?.let { useAppGroup(it.appGroupIdentifier) } }
    val keys = IosDatabaseEncryptionKeyProvider(sharedAccess?.keychainAccessGroup)
    return openEncryptedSqlDelightWallet(
        config = config, databaseLocation = "${sharedAccess?.appGroupIdentifier.orEmpty()}/wallet_${config.walletId}.db", keyNamespace = platform.keyNamespace,
        registry = platform.registry, registrationProjection = platform.projection, managedDatabaseKeyProvider = keys,
        platformKeyProvider = platform.keys, proximityTransportFactory = platform.ble, proximityNfcHostPlatformAdapter = platform.nfc,
        proximityWifiAwareTransportFactory = platform.wifi, openEncryptedDriver = driver::createEncryptedDriver,
        databaseExists = driver::databaseExists, existingManagedKey = keys::readExistingKey,
        openFence = { IosStorageFence.open(sharedAccess?.appGroupIdentifier, it) },
        deleteDatabase = driver::deleteDatabase, maintenanceLocation = { driver.existingLocation() },
    )
}
