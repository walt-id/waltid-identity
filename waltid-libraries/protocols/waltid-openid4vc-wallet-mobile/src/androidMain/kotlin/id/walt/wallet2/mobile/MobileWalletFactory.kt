@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import android.content.Context
import android.content.ComponentName
import androidx.fragment.app.FragmentActivity
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.wallet2.persistence.encryption.AndroidDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.keys.AndroidPlatformKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory
import id.walt.mdoc.proximity.mobile.AndroidBleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.AndroidMdocHostApduService
import id.walt.mdoc.proximity.mobile.AndroidNfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.AndroidWifiAwareProximityTransportFactory
import kotlinx.serialization.ExperimentalSerializationApi

/**
 * App-owned Android HCE service used for mdoc NFC engagement and retrieval.
 *
 * @property serviceClass Dedicated manifest-declared service subclass routing the three mdoc AIDs.
 */
public data class AndroidMobileWalletNfcConfiguration(
    public val serviceClass: Class<out AndroidMdocHostApduService>,
)

/**
 * Android [MobileWallet] factory backed by Android KeyStore and an app-private SQLDelight database.
 *
 * @param context Android context used to open the wallet database.
 */
public actual class MobileWalletFactory(
    private val context: Context,
    private val interactionContextProvider: () -> FragmentActivity? = { null },
    private val nfcConfiguration: AndroidMobileWalletNfcConfiguration? = null,
) {
    /**
     * Creates an Android mobile wallet for [config].
     *
     * The database is named from [MobileWalletConfig.walletId]. The factory wires the Android managed-key
     * provider together with the Crypto2 software-key fallback used for supported unprotected requests.
     */
    public actual suspend fun create(config: MobileWalletConfig): MobileWallet =
        create(config, ClientIdTrustConfiguration())

    public actual suspend fun create(
        config: MobileWalletConfig,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
    ): MobileWallet = createWallet(config, clientIdTrustConfiguration)

    public actual suspend fun create(
        config: MobileWalletConfig,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        walletProviderSource: () -> WalletProviderConnection?,
    ): MobileWallet = createWallet(config, clientIdTrustConfiguration, walletProviderSource)

    private suspend fun createWallet(
        config: MobileWalletConfig,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        walletProviderSource: (() -> WalletProviderConnection?)? = null,
    ): MobileWallet {
        val applicationContext = context.applicationContext
        val driverFactory = DriverFactory(applicationContext)
        val nfcHostAdapter = nfcConfiguration?.let { nfc ->
            val service = ComponentName(applicationContext, nfc.serviceClass)
            AndroidNfcHostPlatformAdapter(applicationContext, service) {
                interactionContextProvider()
            }
        }
        val platformConfig = if (config.credentialRegistry === UnavailableMobileWalletCredentialRegistry) {
            config.copy(
                credentialRegistry = AndroidDigitalCredentialRegistry(applicationContext),
            )
        } else config
        return createEncryptedSqlDelightMobileWallet(
            config = platformConfig,
            walletProviderSource = walletProviderSource,
            clientIdTrustConfiguration = clientIdTrustConfiguration,
            managedDatabaseKeyProvider = AndroidDatabaseEncryptionKeyProvider(applicationContext),
            platformKeyProvider = AndroidPlatformKeyProvider(applicationContext, interactionContextProvider),
            proximityTransportFactory = AndroidBleProximityTransportFactory(applicationContext),
            proximityNfcHostPlatformAdapter = nfcHostAdapter,
            proximityWifiAwareTransportFactory = AndroidWifiAwareProximityTransportFactory(applicationContext),
            openEncryptedDriver = driverFactory::createEncryptedDriver,
            deleteDatabase = driverFactory::deleteDatabase,
            maintenanceLocation = driverFactory::existingLocation,
            registrationProjection = if (platformConfig.credentialRegistry is AndroidDigitalCredentialRegistry) {
                MobileWalletRegistryProjection.AndroidPicker
            } else MobileWalletRegistryProjection.Full,
        )
    }
}
