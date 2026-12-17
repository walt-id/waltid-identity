package id.walt.walletdemo.compose.logic

import id.walt.walletdemo.attestation.DemoKeyAttestationProviders
import android.content.Context
import android.os.LocaleList
import id.walt.wallet2.mobile.MobileWallet
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.persistence.keys.KeyUseAuthorizationPrompt
import id.walt.wallet2.mobile.MobileWalletConfig
import id.walt.wallet2.mobile.MobileWalletFactory
import id.walt.wallet2.mobile.AndroidMobileWalletNfcConfiguration

/**
 * An Android demo [MobileWallet] together with anything the caller must warn the user about.
 *
 * @property wallet The configured wallet.
 * @property transactionDataProfilesWarning Set when the accepted transaction data profiles could not
 *   be loaded, in which case the wallet rejects every request carrying `transaction_data`.
 */
class AndroidDemoMobileWallet(
    val wallet: MobileWallet,
    transactionDataProfilesWarning: String?,
    internal val warningSource: () -> String? = { transactionDataProfilesWarning },
) {
    val transactionDataProfilesWarning: String? get() = warningSource()

    suspend fun bootstrap(signingProtection: WalletDemoSigningProtection): WalletDemoBootstrapResult {
        val demoWallet = MobileDemoWallet(wallet, warningSource)
        val result = demoWallet.bootstrap(signingProtection)
        val availability = demoWallet.signingProtectionAvailability(signingProtection)
        check(availability == WalletDemoSigningProtectionAvailability.Available) {
            "Signing protection is unavailable: $availability"
        }
        check(result.signingProtection == signingProtection) {
            "Open the wallet app to apply the configured signing protection before using Digital Credentials"
        }
        demoWallet.refreshDigitalCredentialRegistration()
        return result
    }
}

/**
 * The single Android [MobileWallet] construction for this demo app.
 *
 * Every Android entry point must go through here, including the Credential Manager provider
 * activity, which the operating system may launch without the wallet's own UI ever having run. A
 * second, independently written [MobileWalletConfig] silently diverges: a different `walletId` opens
 * a different database and so finds no credentials, and omitted `transactionDataProfiles` reject
 * every request carrying `transaction_data` that the main UI would have accepted.
 */
suspend fun createAndroidDemoMobileWallet(
    context: Context,
    config: DemoWalletConfig = DemoWalletConfig(),
    interactionContextProvider: () -> FragmentActivity? = { null },
): AndroidDemoMobileWallet {
    val providerPreferences = createAndroidDemoWalletProviderPreferences(context, config)
    val pinStore = createAndroidDemoPinStore(context, config.walletId)
    val legacy = providerPreferences.load() == null && pinStore.hasPin()
    val transactionDataProfiles = DemoTransactionDataProfiles(config)
    return AndroidDemoMobileWallet(
        wallet = MobileWalletFactory(
            context = context,
            interactionContextProvider = interactionContextProvider,
            nfcConfiguration = AndroidMobileWalletNfcConfiguration(DemoMdocHostApduService::class.java),
        ).create(
            MobileWalletConfig(
                walletId = config.walletId,
                signingIdentity = id.walt.wallet2.mobile.identity.SigningIdentityConfiguration(
                    recoveryProviders = listOf(
                        id.walt.wallet2.recovery.blockstore.BlockStoreIdentityRecovery(context, "wallet-demo"),
                        id.walt.wallet2.recovery.blockstore.BlockStoreIdentityRecovery(context, "wallet-demo",
                            id.walt.wallet2.recovery.blockstore.BlockStoreRecoveryMode.DeviceTransfer),
                    ),
                    alternativeAuthorizations = config.signingProtectionMode.alternativeAuthorizations(),
                ),
                attestationConfig = if (legacy) config.toWalletAttestationConfig() else null,
                transactionDataProfilesLoader = transactionDataProfiles::load,
                paymentCredentialIssuers = config.paymentCredentialIssuers(),
                preferredLocales = LocaleList.getDefault().let { locales ->
                    List(locales.size()) { index -> locales[index].toLanguageTag() }
                },
                defaultKeyUseAuthorizationPolicy =
                    config.signingProtectionMode.defaultSelection.toKeyUseAuthorizationPolicy(),
                keyUseAuthorizationPrompt = KeyUseAuthorizationPrompt(
                    reason = "Authorize wallet signing",
                    cancelText = "Cancel",
                ),
            ),
            DemoClientIdTrust.configuration,
            walletProviderSource = {
                config.toWalletProviderConnection(providerPreferences, providerPreferences.loadForIssuance(pinStore::hasPin))
            },
        ).attachKeyAttestationProviderResolver(DemoKeyAttestationProviders()),
        transactionDataProfilesWarning = null,
        warningSource = { transactionDataProfiles.warning },
    )
}

fun createAndroidDemoWallet(
    context: Context,
    config: DemoWalletConfig = DemoWalletConfig(),
    interactionContextProvider: () -> FragmentActivity? = { null },
): ProximityDemoWallet {

    return LazyProximityDemoWallet {
        createAndroidDemoMobileWallet(context, config, interactionContextProvider).let { created ->
            MobileDemoWallet(created.wallet, warning = created.warningSource,
                preferredSigningProtection = config.signingProtectionMode.defaultSelection)
        }
    }
}
