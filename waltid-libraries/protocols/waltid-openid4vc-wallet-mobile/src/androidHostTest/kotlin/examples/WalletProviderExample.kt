package examples

// doc-snippet:start kotlin-wallet-provider
import android.content.Context
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.issuance.WalletProviderConfig
import id.walt.wallet2.mobile.open

suspend fun openWithProvider(
    context: Context,
    account: WalletConfiguration,
    currentSession: suspend () -> String?,
    resumedActivity: () -> FragmentActivity?,
): Wallet {
    val provider = WalletProviderConfig(
        baseUrl = "https://provider.example",
        servicePath = "org.tenant.wallet-provider",
        bearerToken = currentSession,
    )
    val config = account.copy(issuance = account.issuance.copy(walletProvider = { provider }))
    return Wallet.open(context, config, interactionContextProvider = resumedActivity)
}
// doc-snippet:end kotlin-wallet-provider

// doc-snippet:start kotlin-wallet-provider-choice
fun withProviderChoice(
    account: WalletConfiguration,
    selectedService: () -> String?,
    readSession: suspend (String) -> String?,
): WalletConfiguration {
    val issuance = account.issuance.copy(walletProvider = {
        selectedService()?.let { path ->
            WalletProviderConfig(
                baseUrl = "https://provider.example",
                servicePath = path,
                bearerToken = { readSession(path) },
            )
        }
    })
    return account.copy(issuance = issuance)
}
// doc-snippet:end kotlin-wallet-provider-choice
