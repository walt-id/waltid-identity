package id.walt.wallet2.mobile.history

import id.walt.wallet2.history.*
import id.walt.wallet2.persistence.db.WalletPersistenceQueries
import kotlinx.serialization.json.*
import id.walt.wallet2.mobile.history.HistoryAuthentication.Row

/** The portable record stays in WAL-1874's table. Local linkage and its authentication tag stay outside portability projections. */
internal class SqlWalletHistory(
    private val queries: WalletPersistenceQueries,
    walletId: String,
    databaseKey: ByteArray,
    override val displayLocales: List<String> = emptyList(),
) : WalletHistoryStore {
    private val auth = HistoryAuthentication(walletId, databaseKey)
    private fun row(id: String) = queries.walletHistoryEntry(id, ::Row).executeAsOneOrNull()
    fun close() = auth.close()

    enum class Merge { Added, AlreadyPresent, Suppressed }

    /** Insert a validated portability record in the caller's transaction. A collision cannot change its origin. */
    fun appendPortable(event: JsonObject, imported: Boolean): Merge = queries.transactionWithResult {
        val id = event.getValue("transactionIdentifier").jsonPrimitive.content
        if (queries.walletHistoryWasPurged(auth.mac("purged", id)).executeAsOne()) return@transactionWithResult Merge.Suppressed
        val existing = row(id)
        if (existing == null) {
            queries.appendMigrationHistory(id, event.toString(), if (imported) 1 else 0)
            val inserted = checkNotNull(row(id))
            queries.sealWalletHistory(null, auth.tag(inserted, null), id)
            Merge.Added
        } else {
            // The safe export can omit explicit defaults present in the authenticated original.
            val original = auth.verifiedDocument(existing)
            require(existing.imported == 1L && original == event || portable(original) == event) {
                "History identifier conflict"
            }
            Merge.AlreadyPresent
        }
    }

    override suspend fun record(event: WalletHistoryEvent) = queries.transaction { writeEvent(event.id) { event } }

    override suspend fun update(id: String, change: (HistoryEntry) -> WalletHistoryEvent?) =
        queries.transactionWithResult { writeEvent(id) { it?.let(change) } }

    /** Check the source and commit the report in the same transaction. */
    fun recordPreparedReport(source: HistoryEntry, report: WalletHistoryEvent) = queries.transaction {
        require(row(source.id)?.let(auth::decode) == source) { "History changed while preparing the report" }
        writeEvent(report.id) { report }
    }

    private fun writeEvent(id: String, change: (HistoryEntry?) -> WalletHistoryEvent?): Boolean {
        if (queries.walletHistoryWasPurged(auth.mac("purged", id)).executeAsOne()) return false
        val existing = row(id)
        val prior = existing?.let(auth::decode)
        val event = change(prior) ?: return prior != null
        require(event.id == id)
        val data = event.localRecord().toString()
        val links = Json.encodeToString(HistoryLinks.serializer(), event.links)
        if (existing == null) {
            queries.appendMigrationHistory(event.id, data, 0)
        } else {
            if (existing.record == data && existing.links == links) return true
            event.requireUpdateOf(requireNotNull(prior))
            queries.updateLocalWalletHistory(data, event.id)
        }
        val current = checkNotNull(row(event.id))
        queries.sealWalletHistory(links, auth.tag(current, links), id)
        return true
    }

    override suspend fun get(id: String): HistoryEntry? = row(id)?.let(auth::decode)

    override suspend fun purge(id: String): Boolean = queries.transactionWithResult {
        if (row(id) == null) return@transactionWithResult false
        queries.rememberPurgedWalletHistory(auth.mac("purged", id))
        queries.deleteWalletHistory(id)
        true
    }

    override suspend fun page(type: String?, cursor: String?, limit: Int): HistoryPage = queries.transactionWithResult {
        require(limit in 1..100 && (type == null || type.length in 1..80))
        var before = cursor?.let {
            val sequence = it.substringBefore('.').toLongOrNull()
            require(sequence != null && it == auth.cursorFor(sequence, type)) { "Invalid history cursor" }
            sequence
        } ?: Long.MAX_VALUE
        val found = mutableListOf<Pair<Long, HistoryEntry>>()
        while (found.size <= limit) {
            val rows = queries.walletHistoryWindow(before, 64L, ::Row).executeAsList()
            for (item in rows) {
                val entry = auth.decode(item)
                if (type == null || entry.type == type) found.add(item.sequence to entry)
                if (found.size > limit) break
            }
            if (rows.size < 64 || found.size > limit) break
            before = rows.last().sequence
        }
        val page = found.take(limit)
        HistoryPage(page.map { it.second }, if (found.size > limit) auth.cursorFor(page.last().first, type) else null)
    }

    fun purgeAll() = queries.transaction {
        var before = Long.MAX_VALUE
        while (true) {
            val rows = queries.walletHistoryWindow(before, 64, ::Row).executeAsList()
            if (rows.isEmpty()) break
            rows.forEach { queries.rememberPurgedWalletHistory(auth.mac("purged", it.id)) }
            before = rows.last().sequence
        }
        queries.purgeMigrationHistory()
    }

    fun portableHistory(): List<JsonObject> = queries.transactionWithResult {
        queries.migrationHistory { sequence, id, record, imported, links, tag ->
            portable(auth.verifiedDocument(Row(sequence, id, record, imported, links, tag)))
        }.executeAsList()
    }

    private fun portable(document: JsonObject): JsonObject {
        if (document["walletHistoryVersion"] != JsonPrimitive(1)) return document
        val facts = document.walletHistoryFacts() ?: return JsonObject(document - "walletHistory")
        val type = document.getValue("walletHistoryKind").jsonPrimitive.content
        return buildJsonObject {
            document.forEach { (key, value) -> if (key != "walletHistory") put(key, value) }
            put("walletHistory", Json.encodeToJsonElement(facts.portableFacts(type)))
            if (type == "SecurityException") {
                put("otherTransaction", buildJsonObject { put("description", type) })
            }
        }
    }
}
