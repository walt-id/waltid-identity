package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import id.walt.wallet2.persistence.encryption.IosDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory

internal suspend fun openBuiltInWallet(config: WalletConfiguration, platform: WalletPlatformServices, sharedAccess: WalletAppGroupAccess?): Wallet {
    val driver = DriverFactory().apply { sharedAccess?.let { useAppGroup(it.appGroupIdentifier) } }
    return openEncryptedSqlDelightWallet(
        config = config, databaseLocation = "${sharedAccess?.appGroupIdentifier.orEmpty()}/wallet_${config.walletId}.db", keyNamespace = platform.keyNamespace,
        registry = platform.registry, registrationProjection = platform.projection, managedDatabaseKeyProvider = IosDatabaseEncryptionKeyProvider(sharedAccess?.keychainAccessGroup),
        platformKeyProvider = platform.keys, proximityTransportFactory = platform.ble, proximityNfcHostPlatformAdapter = platform.nfc,
        proximityWifiAwareTransportFactory = platform.wifi, openEncryptedDriver = driver::createEncryptedDriver,
        deleteDatabase = driver::deleteDatabase, maintenanceLocation = { driver.existingLocation() },
    )
}
