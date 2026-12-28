package id.walt.wallet2.mobile.swiftinterop

import id.walt.wallet2.history.*
import id.walt.wallet2.mobile.ReportHandoff
import id.walt.wallet2.mobile.Wallet
import kotlinx.serialization.json.*

/** One filter in the same order used by Kotlin hosts. */
public class WalletBridgeHistoryFilter internal constructor(public val type: String, public val label: String)

/** Swift bridge to the history of the same open wallet. Its serializable DTOs contain local references only on device. */
public class WalletBridgeHistory internal constructor(private val wallet: Wallet) {
    private val json = Json { encodeDefaults = true }

    /** Stable filter identifiers with default labels shared by both demos. */
    public val filters: List<WalletBridgeHistoryFilter> get() = historyFilters.map { WalletBridgeHistoryFilter(it.key, it.value) }

    /** Read a page of summaries without local references or claim details. */
    public suspend fun page(type: String?, cursor: String?, limit: Int): WalletBridgeResult<String> =
        walletBridgeCall { json.encodeToString(HistorySummaryPage.serializer(), wallet.historyPage(type, cursor, limit)) }

    /** Resolve local links without converting credentials or reading their statuses. */
    public suspend fun availableCopies(entryId: String): WalletBridgeResult<String> =
        walletBridgeCall { json.encodeToString(wallet.availableHistoryCredentialIds(entryId)) }

    /** Revalidate the linked copy before returning its details. */
    public suspend fun credential(entryId: String, credentialId: String): WalletBridgeResult<WalletBridgeCredentialRead?> =
        walletBridgeCall { wallet.historyCredential(entryId, credentialId)?.toStatusBridgeRead() }

    /** Read the selected entry once. */
    public suspend fun entry(id: String): WalletBridgeResult<String> = walletBridgeCall {
        wallet.historyEntry(id)?.let { entry ->
            buildJsonObject {
                put("entry", json.encodeToJsonElement(entry))
                put("detail", json.encodeToJsonElement(HistoryDetail.serializer(), entry.details()))
            }.toString()
        } ?: "null"
    }

    /** Purge the selected entry from the current wallet. */
    public suspend fun purge(id: String): WalletBridgeResult<String> = walletBridgeCall { wallet.purgeHistoryEntry(id).toString() }

    /** Clear this wallet's history and retain the markers needed to suppress reimport. */
    public suspend fun purgeAll(): WalletBridgeResult<Unit> = walletBridgeCall { wallet.purgeTransactionHistory() }

    /** Records the observable share-sheet stage for an existing report. */
    public suspend fun handoff(id: String, cancelled: Boolean): WalletBridgeResult<Unit> =
        walletBridgeCall { wallet.recordReportHandoff(id, if (cancelled) ReportHandoff.Cancelled else ReportHandoff.Started) }

    /** Export only public verification material for a separately authorized enrollment. */
    public suspend fun enrollKey(): WalletBridgeResult<String> = walletBridgeCall { wallet.enrollReceiptVerificationKey().toString() }

    /** Sign one excerpt after the user requests it. */
    public suspend fun receipt(id: String): WalletBridgeResult<String> = walletBridgeCall {
        val receipt = wallet.prepareHistoryReport(id)
        buildJsonObject {
            json.encodeToJsonElement(receipt).jsonObject.forEach { (key, value) -> put(key, value) }
            put("review", json.encodeToJsonElement(receipt.review()))
        }.toString()
    }
}
