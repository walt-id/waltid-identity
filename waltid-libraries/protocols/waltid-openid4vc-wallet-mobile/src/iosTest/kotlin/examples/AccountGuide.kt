package examples

// doc-snippet:start kotlin-account-ios
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.open

suspend fun openWallet(walletId: String): Wallet =
    Wallet.open(WalletConfiguration(walletId = walletId))
// doc-snippet:end kotlin-account-ios
