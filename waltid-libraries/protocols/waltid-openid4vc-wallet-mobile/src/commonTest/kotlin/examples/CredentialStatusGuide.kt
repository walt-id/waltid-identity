package examples

import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.status.CredentialStatusRefreshMode
import id.walt.wallet2.status.CredentialStatusRefreshOutcome
import id.walt.wallet2.status.PendingCredentialStatusNotice
import id.walt.wallet2.status.WalletCredentialStatusSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private interface StatusScreen {
    fun render(snapshot: WalletCredentialStatusSnapshot)
    fun showUnavailable()
    fun retryLater(id: String)
    fun reloadRows()
}

// doc-snippet:start kotlin-status
private suspend fun StatusScreen.observe(wallet: Wallet) {
    try {
        wallet.credentialStatuses.collect { render(it) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        showUnavailable()
    }
}

private suspend fun StatusScreen.refresh(wallet: Wallet, id: String) {
    try {
        val results = wallet.refreshCredentialStatuses(listOf(id), CredentialStatusRefreshMode.FORCE)
        for (result in results) {
            when (result.outcome) {
                CredentialStatusRefreshOutcome.DEFERRED -> retryLater(result.reference.credentialId)
                CredentialStatusRefreshOutcome.REMOVED -> reloadRows()
                else -> Unit // Assess completed and unchanged rows in the snapshot below.
            }
        }
        render(wallet.credentialStatusSnapshot())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        showUnavailable()
        throw error
    }
}

private suspend fun dismiss(wallet: Wallet, displayed: PendingCredentialStatusNotice) {
    wallet.acknowledgeCredentialStatusNotice(displayed.reference.credentialId, displayed.version)
}
// doc-snippet:end kotlin-status

@Suppress("UNUSED_VARIABLE")
private suspend fun cards(wallet: Wallet, selectedId: String) {
    // doc-snippet:start kotlin-cards
    val rows = withContext(Dispatchers.Default) { wallet.credentialSummaries() }
    val locales = listOf("de-AT", "en")
    val cards = rows.map { it.id to it.display(locales) }
    val detail = wallet.credentialWithStatus(selectedId)
    val labels = detail?.credential?.let { current ->
        rows.firstOrNull {
            it.id == current.id && it.format == current.format && it.metadataJson == current.metadataJson
        }?.claimLabels(locales)
    }
    // doc-snippet:end kotlin-cards
}
