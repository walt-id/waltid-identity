package id.walt.wallet2.mobile.swiftinterop

import id.walt.wallet2.history.*
import id.walt.wallet2.mobile.Wallet
import kotlinx.serialization.json.*

/** Swift bridge to the history of the same open wallet. Its serializable DTOs contain local references only on device. */
public class WalletBridgeHistory internal constructor(private val wallet: Wallet) {
    private val json = Json { encodeDefaults = true }

    /** Read one filtered page. */
    public suspend fun page(type: String?, cursor: String?, limit: Int): WalletBridgeResult<String> =
        walletBridgeCall { json.encodeToString(HistoryPage.serializer(), wallet.historyPage(type, cursor, limit)) }

    /** Read the selected entry once. */
    public suspend fun entry(id: String): WalletBridgeResult<String> = walletBridgeCall {
        wallet.historyEntry(id)?.let { entry ->
            buildJsonObject {
                put("entry", json.encodeToJsonElement(HistoryEntry.serializer(), entry))
                put("detail", json.encodeToJsonElement(HistoryDetail.serializer(), entry.details()))
            }.toString()
        } ?: "null"
    }

    /** Purge the selected entry from the current wallet. */
    public suspend fun purge(id: String): WalletBridgeResult<String> = walletBridgeCall { wallet.purgeHistoryEntry(id).toString() }

    /** Records the observable share-sheet stage for an existing report. */
    public suspend fun handoff(id: String, cancelled: Boolean): WalletBridgeResult<String> =
        walletBridgeCall { wallet.recordReportHandoff(id, cancelled); "true" }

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
