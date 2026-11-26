package id.walt.walletdemo.compose.logic

import android.content.Context
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.mobile.AndroidMobileWalletNfcConfiguration
import id.walt.wallet2.mobile.MobileWallet
import id.walt.wallet2.mobile.MobileWalletConfig
import id.walt.wallet2.mobile.MobileWalletFactory
import id.walt.wallet2.mobile.identity.MobileWalletKeyAuthorization
import id.walt.wallet2.mobile.issuance.MobileWalletIssuanceConfig
import id.walt.wallet2.mobile.presentation.MobileWalletPresentationConfig
import id.walt.wallet2.persistence.keys.KeyUseAuthorizationPrompt
import id.walt.walletdemo.attestation.DemoKeyAttestationProviders

/**
 * An Android demo [MobileWallet] together with anything the caller must warn the user about.
 *
 * @property wallet The configured wallet.
 * @property transactionDataProfilesWarning Set when the accepted transaction data profiles could not
 *   be loaded, in which case the wallet rejects every request carrying `transaction_data`.
 */
data class AndroidDemoMobileWallet(
    val wallet: MobileWallet,
    val transactionDataProfilesWarning: String?,
) {
    suspend fun bootstrap(signingProtection: WalletDemoSigningProtection): WalletDemoBootstrapResult {
        val demoWallet = MobileDemoWallet(wallet, transactionDataProfilesWarning)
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
    val transactionDataProfiles = config.resolveDemoTransactionDataProfiles()
    return AndroidDemoMobileWallet(
        wallet = MobileWalletFactory(
            context = context,
            interactionContextProvider = interactionContextProvider,
            nfcConfiguration = AndroidMobileWalletNfcConfiguration(DemoMdocHostApduService::class.java),
        ).create(
            MobileWalletConfig(
                walletId = config.walletId,
                keyAuthorization = MobileWalletKeyAuthorization(
                    policy = config.signingProtectionMode.defaultSelection.toKeyUseAuthorizationPolicy(),
                    prompt = KeyUseAuthorizationPrompt(
                        reason = "Authorize wallet signing",
                        cancelText = "Cancel",
                    ),
                ),
                signingIdentity = id.walt.wallet2.mobile.identity.SigningIdentityConfiguration(
                    recoveryProviders = listOf(
                        id.walt.wallet2.recovery.blockstore.BlockStoreIdentityRecovery(context, "wallet-demo"),
                        id.walt.wallet2.recovery.blockstore.BlockStoreIdentityRecovery(context, "wallet-demo",
                            id.walt.wallet2.recovery.blockstore.BlockStoreRecoveryMode.DeviceTransfer),
                    ),
                    alternativeAuthorizations = config.signingProtectionMode.alternativeAuthorizations(),
                ),
                issuance = MobileWalletIssuanceConfig(
                    attestation = config.toWalletAttestationConfig(),
                    walletProvider = config.toWalletProviderConfig(),
                ),
                presentation = MobileWalletPresentationConfig(
                    verifierTrust = DemoClientIdTrust.configuration,
                    transactionDataProfiles = transactionDataProfiles.profiles,
                    paymentCredentialIssuers = config.paymentCredentialIssuers(),
                ),
            ),
        ).attachKeyAttestationProviderResolver(DemoKeyAttestationProviders()),
        transactionDataProfilesWarning = transactionDataProfiles.warning,
    )
}

fun createAndroidDemoWallet(
    context: Context,
    config: DemoWalletConfig = DemoWalletConfig(),
    interactionContextProvider: () -> FragmentActivity? = { null },
): ProximityDemoWallet {

    return LazyProximityDemoWallet {
        createAndroidDemoMobileWallet(context, config, interactionContextProvider).let { created ->
            MobileDemoWallet(created.wallet, warning = created.transactionDataProfilesWarning,
                preferredSigningProtection = config.signingProtectionMode.defaultSelection)
        }
    }
}
