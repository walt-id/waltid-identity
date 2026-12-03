package id.walt.wallet2.mobile

import android.content.ComponentName
import android.content.Context
import androidx.fragment.app.FragmentActivity
import id.walt.mdoc.proximity.mobile.AndroidBleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.AndroidMdocHostApduService
import id.walt.mdoc.proximity.mobile.AndroidNfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.AndroidWifiAwareProximityTransportFactory
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialRegistry
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.persistence.keys.AndroidPlatformKeyProvider

/**
 * App-owned Android HCE service used for mdoc NFC engagement and retrieval.
 *
 * @property serviceClass Dedicated manifest-declared service subclass routing the three mdoc AIDs.
 */
public data class AndroidWalletNfcConfiguration(
    public val serviceClass: Class<out AndroidMdocHostApduService>,
)

/**
 * Opens persistent storage, initializing it on first use. Reopen with the same wallet ID, storage and key.
 * The caller owns the handle and must finish active work before calling [Wallet.close].
 * Opening can fail if storage is unavailable or the configured key cannot unlock the database.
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
    val nfcHostAdapter = nfcConfiguration?.let { nfc ->
        val service = ComponentName(applicationContext, nfc.serviceClass)
        AndroidNfcHostPlatformAdapter(applicationContext, service) {
            interactionContextProvider()
        }
    }
    val registry = config.digitalCredentials.resolveRegistry {
        AndroidDigitalCredentialRegistry(applicationContext)
    }
    val platform = WalletPlatformServices(
        keys = AndroidPlatformKeyProvider(applicationContext, interactionContextProvider),
        keyNamespace = "${applicationContext.packageName}/${config.walletId}",
        registry = registry,
        ble = AndroidBleProximityTransportFactory(applicationContext),
        nfc = nfcHostAdapter,
        wifi = AndroidWifiAwareProximityTransportFactory(applicationContext),
    )
    return when (val persistence = config.persistence) {
        is WalletPersistence.HostManaged -> openHostWallet(config, persistence.store, platform)
        is WalletPersistence.BuiltIn -> openBuiltInWallet(config, platform, applicationContext)
    }
}
