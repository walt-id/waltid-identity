package id.walt.wallet2.mobile.migration

import id.walt.wallet2.mobile.persistence.*
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.history.*
import id.walt.wallet2.mobile.history.ProtectedWalletHistory
import id.walt.wallet2.mobile.history.HistoryAuthentication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class HostMigrationStorage(private val records: HostRecords, private val credentials: HostCredentialStore,
    private val auth: HistoryAuthentication,
) : MigrationStorage, ProtectedWalletHistory {
    override val log: ProtectedWalletHistory get() = this
    override fun close() = auth.close()
    @Serializable private data class Metadata(val imported: Long, val links: String?, val tag: String)
    private fun meta(seq: String) = WalletRecordKey("history-auth", seq)
    private fun purgeKey(id: String) = WalletRecordKey("history-purged", auth.mac("purged", id))
    private fun data(seq: String) = WalletRecordKey("history", seq)

    private suspend fun HostRecords.Transaction.row(seq: String): HistoryAuthentication.Row? {
        val record = get(data(seq)) ?: return null
        val metadata = get(meta(seq))?.let { Json.decodeFromString<Metadata>(it) }
        val id = migrationJson.parseToJsonElement(record).jsonObject.getValue("transactionIdentifier").jsonPrimitive.content
        check(get(historyId(id)) == seq) { "Wallet history identifier mismatch" }
        return HistoryAuthentication.Row(seq.toLong(), id, record, metadata?.imported ?: 0, metadata?.links, metadata?.tag)
    }

    private suspend fun HostRecords.Transaction.seal(seq: String, id: String, data: String, imported: Boolean, links: String?) {
        val source = if (imported) 1L else 0L
        val row = HistoryAuthentication.Row(seq.toLong(), id, data, source, links, null)
        write(meta(seq), Json.encodeToString(Metadata(source, links, auth.tag(row, links))))
    }

    override suspend fun record(event: WalletHistoryEvent) = records.transaction { writeEvent(event) }

    override suspend fun recordPreparedReport(source: HistoryEntry, report: WalletHistoryEvent) = records.transaction {
        val current = get(historyId(source.id))?.let { row(it) }?.let(auth::decode)
        check(current == source) { "History changed while preparing the report" }
        writeEvent(report)
    }

    private suspend fun HostRecords.Transaction.writeEvent(event: WalletHistoryEvent) {
        if (get(purgeKey(event.id)) != null) return
        val seq = get(historyId(event.id)) ?: next("history")
        val content = event.portable().toString()
        val links = Json.encodeToString(event.links)
        val prior = row(seq)
        if (prior != null) {
            val entry = auth.decode(prior)
            if (prior.record == content && links == prior.links) return
            event.requireUpdateOf(entry)
        }
        write(historyId(event.id), seq)
        write(data(seq), content)
        seal(seq, event.id, content, false, links)
        advanceInventoryRevision()
    }

    override suspend fun get(id: String): HistoryEntry? = records.transaction {
        get(historyId(id))?.let { row(it) }?.let(auth::decode)
    }

    override suspend fun purge(id: String): Boolean = records.transaction {
        val seq = get(historyId(id)) ?: return@transaction false
        write(data(seq), null)
        write(meta(seq), null)
        write(historyId(id), null)
        write(purgeKey(id), "1")
        advanceInventoryRevision()
        true
    }

    override suspend fun page(type: String?, cursor: String?, limit: Int): HistoryPage {
        require(limit in 1..100 && (type == null || type.length in 1..80))
        val before = cursor?.let { token ->
            val n = token.substringBefore('.').toLong()
            require(n > 0 && auth.cursorFor(n, type) == token) { "Invalid history cursor" }
            n
        }
        val entries = mutableListOf<Pair<Long, HistoryEntry>>()
        var sequence = before?.minus(1) ?: (records.get(WalletRecordKey("sequences", "history"))?.toLong() ?: 0)
        while (sequence > 0 && entries.size <= limit) {
            val entry = records.transaction { row(position(sequence))?.let(auth::decode) }
            if (entry != null && (type == null || type == entry.type)) entries.add(sequence to entry)
            sequence--
        }
        val page = entries.take(limit)
        return HistoryPage(page.map { it.second }, if (entries.size > limit) auth.cursorFor(page.last().first, type) else null)
    }

    private val visit = WalletRecordKey("migration", "visiting-item")
    private fun item(id: String) = WalletRecordKey("restore-items", id)
    private fun session(id: String) = WalletRecordKey("restore-sessions", id)
    private fun historyId(id: String) = WalletRecordKey("history-ids", id)
    private fun position(n: Long) = n.toString().padStart(19, '0')

    private suspend fun HostRecords.Transaction.next(collection: String): String {
        val key = WalletRecordKey("sequences", collection)
        val n = (get(key)?.toLong() ?: 0) + 1
        check(n > 0) { "Wallet sequence exhausted" }
        write(key, n.toString())
        return position(n)
    }

    override suspend fun revision() = MigrationRevision(records.get(inventoryRevisionKey)?.toLong() ?: 0, false)
    // Host credential scans page and enforce the common count/byte limits while streaming.
    override suspend fun checkCredentialBudget(maxCount: Int, maxBytes: Int) = Unit

    override suspend fun historyPage(afterId: String?, limit: Int): List<JsonObject> {
        val cursor = afterId?.let { records.get(historyId(it)) ?: return emptyList() }
        return records.page("history", cursor, limit).mapNotNull { (seq, _) ->
            records.transaction { row(seq)?.let { stored ->
                auth.checkIntegrity(stored)
                migrationJson.parseToJsonElement(stored.record).jsonObject
            } }
        }
    }

    override suspend fun purgeHistory() {
        // The revision closes the range over records scanned outside the atomic commit.
        while (true) {
            val version = revision().revision
            val entries = records.entries("history").toList()
            if (records.transaction {
                if ((get(inventoryRevisionKey)?.toLong() ?: 0) != version) return@transaction false
                for ((seq, value) in entries) {
                    val id = migrationJson.parseToJsonElement(value).jsonObject.getValue("transactionIdentifier").jsonPrimitive.content
                    write(WalletRecordKey("history", seq), null)
                    write(historyId(id), null)
                    write(meta(seq), null)
                    write(purgeKey(id), "1")
                }
                advanceInventoryRevision()
                true
            }) return
        }
    }

    private suspend fun HostRecords.Transaction.append(event: JsonObject, imported: Boolean) {
        val id = event.getValue("transactionIdentifier").jsonPrimitive.content
        if (get(purgeKey(id)) != null) return
        val index = historyId(id)
        val previous = get(index)
        if (previous != null) {
            require(migrationJson.parseToJsonElement(requireNotNull(get(WalletRecordKey("history", previous)))) == event) {
                "A different history entry already uses this transaction ID"
            }
            return
        }
        val seq = next("history")
        seal(seq, id, event.toString(), imported, null)
        write(index, seq)
        write(WalletRecordKey("history", seq), event.toString())
        advanceInventoryRevision()
    }

    override suspend fun items() = records.entries("restore-order").map { (_, id) ->
        migrationJson.decodeFromString<MigrationItemRecord>(requireNotNull(records.get(item(id))))
    }.toList()

    override suspend fun itemForSession(sessionId: String): MigrationItemRecord? {
        val id = records.get(session(sessionId)) ?: return null
        return migrationJson.decodeFromString(requireNotNull(records.get(item(id))))
    }

    override suspend fun accept(revision: Long, document: String, history: List<JsonObject>?, items: List<SelectedMigrationItem>) = records.transaction {
        require((get(inventoryRevisionKey)?.toLong() ?: 0) == revision) { "Wallet changed. Review the import again." }
        val receipt = WalletRecordKey("restore-receipts", document)
        history?.forEach { append(it, imported = true) }
        write(receipt, history?.size?.toString() ?: get(receipt) ?: "0")
        for ((row, credential) in items) {
            if (get(item(row.id)) != null) continue
            if (credential != null) credentials.store(this, credential)
            val result = row.copy(item = row.item.copy(staged = null), state = if (credential == null) row.state else "Restored")
            write(item(row.id), migrationJson.encodeToString(result))
            write(WalletRecordKey("restore-order", next("restore-order")), row.id)
            advanceInventoryRevision()
        }
    }

    // The host commits direct credentials with their receipt and never creates a separately staged override.
    override suspend fun finishStaged(row: MigrationItemRecord, state: String): Unit = error("Unexpected staged host credential")

    override suspend fun beginVisit(itemId: String) = records.transaction {
        val current = migrationJson.decodeFromString<MigrationItemRecord>(requireNotNull(get(item(itemId))))
        check(current.state == "Pending" && current.sessionId == null) { "Resume the current issuer request" }
        write(visit, itemId)
    }

    override suspend fun visitingItem(): MigrationItemRecord? = records.transaction {
        get(visit)?.let { id -> get(item(id))?.let { migrationJson.decodeFromString<MigrationItemRecord>(it) } }
    }

    override suspend fun releaseUnaccepted(session: String) = records.transaction {
        val index = session(session)
        val id = get(index) ?: return@transaction
        val current = migrationJson.decodeFromString<MigrationItemRecord>(requireNotNull(get(item(id))))
        if (current.state == "Pending" && current.sessionId == session) {
            write(item(id), migrationJson.encodeToString(current.copy(sessionId = null)))
            write(index, null)
            advanceInventoryRevision()
        }
    }

    override suspend fun link(row: MigrationItemRecord, session: String, fromVisit: Boolean) = records.transaction {
        val visiting = get(visit)
        if (fromVisit && visiting != row.id) return@transaction
        val addr = item(row.id)
        val current = migrationJson.decodeFromString<MigrationItemRecord>(requireNotNull(get(addr)))
        check(current.state == "Pending" && current.sessionId == null && get(session(session)) == null) { "Resume the current issuer request" }
        write(addr, migrationJson.encodeToString(current.copy(sessionId = session)))
        write(session(session), row.id)
        if (visiting == row.id) write(visit, null)
        advanceInventoryRevision()
    }

    override suspend fun finishIssuance(credential: String, session: String) = records.transaction {
        val id = get(session(session)) ?: return@transaction
        val current = migrationJson.decodeFromString<MigrationItemRecord>(requireNotNull(get(item(id))))
        if (current.state == "Pending") {
            write(item(id), migrationJson.encodeToString(current.copy(state = "Reissued", credentialId = credential)))
            advanceInventoryRevision()
        }
    }

    override suspend fun deleteWithHistory(record: StoredCredential, event: JsonObject) = records.transaction {
        if (!credentials.matches(this, record) || !credentials.remove(this, record.id)) return@transaction false
        append(event, imported = false)
        true
    }
}
