package examples

// doc-snippet:start kotlin-block-store
import android.content.Context
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.identity.SigningIdentityConfiguration
import id.walt.wallet2.recovery.blockstore.BlockStoreIdentityRecovery

fun accountConfig(context: Context, account: String): WalletConfiguration {
    val provider = BlockStoreIdentityRecovery(context, namespace = account)
    return WalletConfiguration(
        walletId = account,
        signingIdentity = SigningIdentityConfiguration(recoveryProviders = listOf(provider)),
    )
}
// doc-snippet:end kotlin-block-store
