package examples

// doc-snippet:start kotlin-open-wallet
import android.content.Context
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.credentials.CredentialSummary
import id.walt.wallet2.mobile.open
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

suspend fun storedCards(context: Context): List<CredentialSummary> {
    val wallet = Wallet.open(context)
    try {
        return wallet.credentialSummaries()
    } finally {
        withContext(NonCancellable) { wallet.close() }
    }
}
// doc-snippet:end kotlin-open-wallet
