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
    enterpriseSessionToken: String,
    resumedActivity: () -> FragmentActivity?,
): Wallet {
    val provider = WalletProviderConfig(
        baseUrl = "https://org.enterprise-sandbox.waltid.dev",
        servicePath = "org.tenant.wallet-provider",
        bearerToken = enterpriseSessionToken,
    )
    val config = account.copy(issuance = account.issuance.copy(walletProvider = provider))
    return Wallet.open(context, config, interactionContextProvider = resumedActivity)
}
// doc-snippet:end kotlin-wallet-provider
