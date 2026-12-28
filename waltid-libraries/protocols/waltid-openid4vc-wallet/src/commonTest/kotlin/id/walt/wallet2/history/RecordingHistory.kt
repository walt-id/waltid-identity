package id.walt.wallet2.history

import kotlinx.serialization.json.jsonPrimitive

internal class RecordingHistory(override val displayLocales: List<String>? = null) : WalletHistoryStore {
    val events = mutableMapOf<String, WalletHistoryEvent>()

    override suspend fun record(event: WalletHistoryEvent) {
        if (events[event.id] == event) return
        get(event.id)?.let(event::requireUpdateOf)
        events[event.id] = event
    }

    override suspend fun get(id: String) = events[id]?.run {
        HistoryEntry(id, time.toString(), type, portable().getValue("transactionResult").jsonPrimitive.content,
            HistoryProvenance.Wallet, facts, links)
    }

    override suspend fun update(id: String, change: (HistoryEntry) -> WalletHistoryEvent?): Boolean {
        val entry = get(id) ?: return false
        change(entry)?.let { record(it) }
        return true
    }

    override suspend fun purge(id: String) = events.remove(id) != null
    override suspend fun page(type: String?, cursor: String?, limit: Int) = error("Unexpected history page read")
}
