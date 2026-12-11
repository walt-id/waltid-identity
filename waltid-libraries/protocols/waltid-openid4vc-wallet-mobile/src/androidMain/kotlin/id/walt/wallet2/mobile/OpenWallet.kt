package id.walt.wallet2.mobile

import android.content.ComponentName
import android.content.Context
import androidx.fragment.app.FragmentActivity
import id.walt.mdoc.proximity.mobile.AndroidBleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.AndroidMdocHostApduService
import id.walt.mdoc.proximity.mobile.AndroidNfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.AndroidWifiAwareProximityTransportFactory
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.persistence.encryption.AndroidDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.keys.AndroidPlatformKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory

/**
 * App-owned Android HCE service used for mdoc NFC engagement and retrieval.
 *
 * @constructor Supply the app's manifest-declared HCE service when opening a wallet for NFC.
 */
public data class AndroidWalletNfcConfiguration(
    /** Dedicated manifest-declared service subclass routing the three mdoc AIDs. */
    public val serviceClass: Class<out AndroidMdocHostApduService>,
)

/**
 * Opens persistent storage, initializing it on first use. Reopen with the same wallet ID, storage and key.
 * System picker registration is off by default. Select a registry before opening to enable it.
 * The caller owns the handle and must finish active work before calling [Wallet.close].
 * Opening can fail if storage is unavailable or the configured key cannot unlock the database.
 * Keep managed wallet access, including background maintenance, in one Android process.
 * Within that process, concurrent opens share the same durably stored database key.
 *
 * @param config Wallet identity, persistence and feature settings.
 * @param context Android context used to resolve application storage.
 * @param nfcConfiguration Manifest-declared HCE service for NFC engagement, when enabled.
 * @param interactionContextProvider Returns the currently resumed activity at prompt time, or null if unavailable.
 */
public suspend fun Wallet.Companion.open(
    context: Context,
    config: WalletConfiguration = WalletConfiguration(),
    nfcConfiguration: AndroidWalletNfcConfiguration? = null,
    interactionContextProvider: () -> FragmentActivity? = { null },
): Wallet {
    val applicationContext = context.applicationContext
    val driverFactory = DriverFactory(applicationContext)
    val nfcHostAdapter = nfcConfiguration?.let { nfc ->
        val service = ComponentName(applicationContext, nfc.serviceClass)
        AndroidNfcHostPlatformAdapter(applicationContext, service) {
            interactionContextProvider()
        }
    }
    val registry = config.digitalCredentials.resolveRegistry {
        AndroidDigitalCredentialRegistry(applicationContext)
    }
    val android = registry as? AndroidDigitalCredentialRegistry
    return openEncryptedSqlDelightWallet(
        config = config,
        databaseLocation = applicationContext.noBackupFilesDir.resolve("${walletDatabaseName(config.walletId)}.db").canonicalPath,
        keyNamespace = "${applicationContext.packageName}/${config.walletId}",
        registry = android?.forWallet(config.digitalCredentials.annexCReaderPolicy != null) ?: registry,
        registrationProjection = android?.projection ?: RegistryProjection.Full,
        managedDatabaseKeyProvider = AndroidDatabaseEncryptionKeyProvider(applicationContext),
        platformKeyProvider = AndroidPlatformKeyProvider(applicationContext, interactionContextProvider),
        proximityTransportFactory = AndroidBleProximityTransportFactory(applicationContext),
        proximityNfcHostPlatformAdapter = nfcHostAdapter,
        proximityWifiAwareTransportFactory = AndroidWifiAwareProximityTransportFactory(applicationContext),
        openEncryptedDriver = driverFactory::createEncryptedDriver,
        deleteDatabase = { driverFactory.deleteDatabase(it, config.persistence.databaseKeySource == DatabaseKeySource.Managed) },
        maintenanceLocation = driverFactory::existingLocation,
    )
}
