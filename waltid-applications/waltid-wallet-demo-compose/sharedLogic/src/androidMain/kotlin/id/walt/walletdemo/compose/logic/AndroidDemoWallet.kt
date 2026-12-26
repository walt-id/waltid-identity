package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.identity.SigningIdentityConfiguration
import id.walt.wallet2.recovery.blockstore.BlockStoreIdentityRecovery
import id.walt.wallet2.recovery.blockstore.BlockStoreRecoveryMode

import android.content.Context
import android.net.Uri
import kotlinx.serialization.json.Json
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.mobile.AndroidWalletNfcConfiguration
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.AnnexCReaderPolicy
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialsConfiguration
import id.walt.wallet2.mobile.open
import id.walt.wallet2.mobile.identity.WalletKeyAuthorization
import id.walt.wallet2.mobile.presentation.PresentationConfiguration
import id.walt.wallet2.persistence.keys.KeyUseAuthorizationPrompt

/**
 * An Android demo [Wallet] together with anything the caller must warn the user about.
 *
 * @property wallet The configured wallet.
 * @property transactionDataProfilesWarning Set when the accepted transaction data profiles could not
 *   be loaded, in which case the wallet rejects every request carrying `transaction_data`.
 */
class AndroidDemoWallet(
    val wallet: Wallet,
    private val warningSource: () -> String?,
) {
    val transactionDataProfilesWarning: String? get() = warningSource()

    suspend fun bootstrap(signingProtection: WalletDemoSigningProtection): WalletDemoBootstrapResult {
        val demoWallet = SdkDemoWallet(wallet, warningSource)
        val availability = demoWallet.signingProtectionAvailability(signingProtection)
        check(availability == WalletDemoSigningProtectionAvailability.Available) {
            "Signing protection is unavailable: $availability"
        }
        val result = demoWallet.bootstrap(signingProtection)
        check(result.signingProtection == signingProtection) {
            "Open the wallet app to apply the configured signing protection before using Digital Credentials"
        }
        demoWallet.refreshDigitalCredentialRegistration()
        return result
    }
}

/**
 * The single Android [Wallet] construction for this demo app.
 *
 * Every Android entry point must go through here, including the Credential Manager provider
 * activity, which the operating system may launch without the wallet's own UI ever having run. A
 * second, independently written [WalletConfiguration] silently diverges: a different `walletId` opens
 * a different database and so finds no credentials, and omitted `transactionDataProfiles` reject
 * every request carrying `transaction_data` that the main UI would have accepted.
 */
suspend fun openAndroidDemoWallet(
    context: Context,
    config: DemoWalletConfig = DemoWalletConfig(),
    interactionContextProvider: () -> FragmentActivity? = { null },
): AndroidDemoWallet {
    val transactionDataProfiles = DemoTransactionDataProfiles(config)
    return AndroidDemoWallet(
        wallet = Wallet.open(
            context = context,
            interactionContextProvider = interactionContextProvider,
            nfcConfiguration = AndroidWalletNfcConfiguration(DemoMdocHostApduService::class.java),
            config = WalletConfiguration(
                walletId = config.walletId,
                // The demo lets the system picker display matching scalar values for simple mdoc requests.
                digitalCredentials = DigitalCredentialsConfiguration(
                    annexCReaderPolicy = AnnexCReaderPolicy.AllowUntrusted(),
                    registry = AndroidDigitalCredentialRegistry(context, includeClaimValues = true),
                ),
                keyAuthorization = WalletKeyAuthorization(
                    policy = config.signingProtectionMode.defaultSelection.toKeyUseAuthorizationPolicy(),
                    prompt = KeyUseAuthorizationPrompt(
                        reason = "Authorize wallet signing",
                        cancelText = "Cancel",
                    ),
                ),
                signingIdentity = SigningIdentityConfiguration(
                    recoveryProviders = listOf(
                        BlockStoreIdentityRecovery(context, "wallet-demo"),
                        BlockStoreIdentityRecovery(context, "wallet-demo",
                            BlockStoreRecoveryMode.DeviceTransfer),
                    ),
                    alternativeAuthorizations = config.signingProtectionMode.alternativeAuthorizations(),
                ),
                issuance = config.issuanceConfiguration(createAndroidDemoWalletProviderPreferences(context, config)),
                presentation = PresentationConfiguration(
                    verifierTrust = config.historyTestCaPem?.let(DemoClientIdTrust::withHistoryTestAnchor) ?: DemoClientIdTrust.configuration,
                    transactionDataProfilesLoader = transactionDataProfiles::load,
                    paymentCredentialIssuers = config.paymentCredentialIssuers(),
                ),
            ),
        ),
        warningSource = { transactionDataProfiles.warning },
    )
}

fun createAndroidDemoWallet(
    context: Context,
    config: DemoWalletConfig = DemoWalletConfig(),
    recovery: AndroidIssuanceRecovery = AndroidIssuanceRecovery(),
    interactionContextProvider: () -> FragmentActivity? = { null },
): MobileDemoWallet = lazyAndroidDemoWallet(context, config.walletId) {
    val account = recovery.account(config.walletId)
    val interaction = AndroidIssuanceRecovery.Interaction(interactionContextProvider)
    val created = openAndroidDemoWallet(context.applicationContext, config, interaction::activity)
    val wallet = SdkDemoWallet(created.wallet, warning = { created.transactionDataProfilesWarning },
        preferredSigningProtection = config.signingProtectionMode.defaultSelection)
    recovery.regular(config.walletId, account, wallet, interaction)
}

/** The main wallet can reapprove a provider offer after process loss. Only route its new browser state. */
fun matchesWalletAuthorization(context: Context, walletId: String, redirectUri: String, callback: Uri): Boolean {
    if (!callback.isHierarchical || callback.fragment != null || callback.buildUpon().clearQuery().build().toString() != redirectUri) return false
    val state = callback.getQueryParameters("state").singleOrNull()?.takeIf { it.isNotBlank() } ?: return false
    val saved = context.applicationContext.getSharedPreferences("wallet-browser-issuance", Context.MODE_PRIVATE)
        .getString(walletId, null) ?: return false
    val pending = runCatching { Json.decodeFromString<BrowserIssuance>(saved) }.getOrNull() ?: return false
    return pending.redirectUri == redirectUri && pending.state == state
}

internal fun lazyAndroidDemoWallet(context: Context, walletId: String, create: suspend () -> MobileDemoWallet): MobileDemoWallet {
    val preferences = context.applicationContext.getSharedPreferences("wallet-browser-issuance", Context.MODE_PRIVATE)
    return LazyMobileDemoWallet(
        readAuthorization = { preferences.getString(walletId, null) },
        writeAuthorization = { value -> check(preferences.edit().putString(walletId, value).commit()) { "Could not save browser issuance" } },
        createWallet = create,
    )
}
