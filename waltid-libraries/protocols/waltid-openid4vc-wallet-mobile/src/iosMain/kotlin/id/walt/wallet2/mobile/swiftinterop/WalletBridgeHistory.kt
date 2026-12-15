package id.walt.wallet2.mobile.swiftinterop

import id.walt.wallet2.history.*
import id.walt.wallet2.mobile.ReportHandoff
import id.walt.wallet2.mobile.Wallet
import kotlinx.serialization.json.*

/** Swift bridge to the history of the same open wallet. Its serializable DTOs contain local references only on device. */
public class WalletBridgeHistory internal constructor(private val wallet: Wallet) {
    private val json = Json { encodeDefaults = true }

    private fun entryJson(entry: HistoryEntry) = buildJsonObject {
        json.encodeToJsonElement(entry).jsonObject.forEach { (key, value) -> put(key, value) }
        put("summary", json.encodeToJsonElement(entry.summary()))
    }

    /** Read one filtered page. */
    public suspend fun page(type: String?, cursor: String?, limit: Int): WalletBridgeResult<String> =
        walletBridgeCall {
            val page = wallet.historyPage(type, cursor, limit)
            buildJsonObject {
                put("entries", JsonArray(page.entries.map(::entryJson)))
                put("nextCursor", page.nextCursor)
                put("filters", json.encodeToJsonElement(historyFilters))
            }.toString()
        }

    /** Read the selected entry once. */
    public suspend fun entry(id: String): WalletBridgeResult<String> = walletBridgeCall {
        wallet.historyEntry(id)?.let { entry ->
            buildJsonObject {
                put("entry", entryJson(entry))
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
