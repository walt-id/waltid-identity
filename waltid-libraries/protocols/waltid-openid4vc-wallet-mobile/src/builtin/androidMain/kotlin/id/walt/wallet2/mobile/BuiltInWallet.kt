package id.walt.wallet2.mobile

import android.content.Context
import id.walt.wallet2.persistence.encryption.AndroidDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory

internal suspend fun openBuiltInWallet(config: WalletConfiguration, platform: WalletPlatformServices, context: Context): Wallet {
    val driver = DriverFactory(context)
    val keys = AndroidDatabaseEncryptionKeyProvider(context)
    return openEncryptedSqlDelightWallet(
        config = config, databaseLocation = context.getDatabasePath("wallet_${config.walletId}.db").canonicalPath, keyNamespace = platform.keyNamespace,
        registry = platform.registry, registrationProjection = platform.projection, managedDatabaseKeyProvider = keys,
        platformKeyProvider = platform.keys, proximityTransportFactory = platform.ble, proximityNfcHostPlatformAdapter = platform.nfc,
        proximityWifiAwareTransportFactory = platform.wifi, openEncryptedDriver = driver::createEncryptedDriver,
        databaseExists = driver::databaseExists, existingManagedKey = keys::readExistingKey,
        openFence = { AndroidStorageFence.open(context, it) },
        deleteDatabase = driver::deleteDatabase, maintenanceLocation = driver::existingLocation,
    )
}
