package examples

// doc-snippet:start kotlin-account-android
import android.content.Context
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.open

suspend fun openWallet(context: Context, walletId: String, currentActivity: () -> FragmentActivity?): Wallet =
    Wallet.open(context, WalletConfiguration(walletId = walletId), interactionContextProvider = currentActivity)
// doc-snippet:end kotlin-account-android
