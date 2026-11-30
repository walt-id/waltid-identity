package id.walt.wallet2.mobile.migration

import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.mobile.persistence.*
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class HostMigrationStorage(private val records: HostRecords, private val credentials: HostCredentialStore) : MigrationStorage {
    private val visit = WalletRecordKey("migration", "visiting-item")
    private fun itemKey(id: String) = WalletRecordKey("restore-items", id)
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

    private suspend fun historyBudget(): Pair<Int, Long> {
        var count = 0
        var bytes = 0L
        records.entries("history").collect { (_, value) ->
            bytes += value.encodeToByteArray().size
            checkMigrationHistoryBudget((++count).toLong(), bytes)
        }
        return count to bytes
    }

    override suspend fun historyCount() = historyBudget().first

    override suspend fun historyPage(afterId: String?, limit: Int): List<JsonObject> {
        val cursor = afterId?.let { records.get(historyId(it)) ?: return emptyList() }
        return records.page("history", cursor, limit).map { migrationJson.parseToJsonElement(it.second).jsonObject }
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
                }
                advanceInventoryRevision()
                true
            }) return
        }
    }

    private suspend fun HostRecords.Transaction.append(event: JsonObject): Boolean {
        val id = event.getValue("transactionIdentifier").jsonPrimitive.content
        val index = historyId(id)
        val previous = get(index)
        if (previous != null) {
            require(migrationJson.parseToJsonElement(requireNotNull(get(WalletRecordKey("history", previous)))) == event) {
                "A different history entry already uses this transaction ID"
            }
            return false
        }
        val seq = next("history")
        write(index, seq)
        write(WalletRecordKey("history", seq), event.toString())
        advanceInventoryRevision()
        return true
    }

    private fun decodeItem(value: String): MigrationItemRecord {
        val row = migrationJson.decodeFromString<MigrationItemRecord>(value)
        return row.copy(item = row.item.copy(display = row.item.display.copy(id = row.id)))
    }

    override suspend fun item(id: String) = records.get(itemKey(id))?.let(::decodeItem)

    override suspend fun itemsForDocument(documentId: String) = records.entries("restore-order")
        .filter { (_, id) -> id.startsWith("$documentId/") }
        .mapNotNull { (_, id) -> item(id) }.toList()

    override suspend fun pendingItems() = records.entries("restore-order")
        .mapNotNull { (_, id) -> item(id)?.takeIf { it.state == "Pending" } }.toList()

    override suspend fun itemForSession(sessionId: String): MigrationItemRecord? {
        val id = records.get(session(sessionId)) ?: return null
        return item(id)
    }

    override suspend fun accept(revision: Long, history: List<JsonObject>?, items: List<SelectedMigrationItem>): Boolean {
        val before = if (history.isNullOrEmpty()) 0 to 0L else historyBudget()
        return records.transaction {
            var credentialsChanged = false
            require((get(inventoryRevisionKey)?.toLong() ?: 0) == revision) { "Wallet changed. Review the import again." }
            var (count, bytes) = before
            for (event in history.orEmpty()) {
                if (append(event)) {
                    bytes += event.toString().encodeToByteArray().size
                    checkMigrationHistoryBudget((++count).toLong(), bytes)
                }
            }
            for ((row, credential) in items) {
                if (get(itemKey(row.id)) != null) continue
                if (credential != null) {
                    credentials.store(this, credential)
                    credentialsChanged = true
                }
                val result = row.copy(item = row.item.copy(staged = null))
                write(itemKey(row.id), migrationJson.encodeToString(result))
                write(WalletRecordKey("restore-order", next("restore-order")), row.id)
                advanceInventoryRevision()
            }
            credentialsChanged
        }
    }

    override suspend fun beginVisit(itemId: String) = records.transaction {
        val current = migrationJson.decodeFromString<MigrationItemRecord>(requireNotNull(get(itemKey(itemId))))
        check(current.state == "Pending" && current.sessionId == null) { "Resume the current issuer request" }
        write(visit, itemId)
    }

    override suspend fun visitingItem(): MigrationItemRecord? = records.transaction {
        get(visit)?.let { id -> get(itemKey(id))?.let(::decodeItem) }
    }

    override suspend fun releaseSession(session: String) = records.transaction {
        val index = session(session)
        val id = get(index) ?: return@transaction
        val current = migrationJson.decodeFromString<MigrationItemRecord>(requireNotNull(get(itemKey(id))))
        if (current.state == "Pending" && current.sessionId == session) {
            write(itemKey(id), migrationJson.encodeToString(current.copy(sessionId = null)))
            write(index, null)
            advanceInventoryRevision()
        }
    }

    override suspend fun link(row: MigrationItemRecord, session: String, fromVisit: Boolean) = records.transaction {
        val visiting = get(visit)
        if (fromVisit && visiting != row.id) return@transaction
        val addr = itemKey(row.id)
        val current = migrationJson.decodeFromString<MigrationItemRecord>(requireNotNull(get(addr)))
        check(current.state == "Pending" && current.sessionId == null && get(session(session)) == null) { "Resume the current issuer request" }
        write(addr, migrationJson.encodeToString(current.copy(sessionId = session)))
        write(session(session), row.id)
        if (visiting == row.id) write(visit, null)
        advanceInventoryRevision()
    }

    override suspend fun finishIssuance(credential: String, session: String) = records.transaction {
        val id = get(session(session)) ?: return@transaction
        val current = migrationJson.decodeFromString<MigrationItemRecord>(requireNotNull(get(itemKey(id))))
        if (current.state == "Pending") {
            write(itemKey(id), migrationJson.encodeToString(current.copy(state = "Reissued", credentialId = credential)))
            advanceInventoryRevision()
        }
    }

    override suspend fun deleteWithHistory(record: StoredCredential, event: JsonObject) = records.transaction {
        if (!credentials.matches(this, record) || !credentials.remove(this, record.id)) return@transaction false
        append(event)
        true
    }
}
