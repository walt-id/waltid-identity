package id.walt.wallet2.mobile.migration

import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.persistence.db.Pending_override_deletions
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.persistence.db.Migration_restore_items
import id.walt.wallet2.persistence.db.WalletPersistenceQueries
import id.walt.wallet2.persistence.stores.SqlDelightCredentialStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class SqlMigrationStorage(private val queries: WalletPersistenceQueries, overrideStore: WalletCredentialStore?) : MigrationStorage {
    // Only the store constructed with these queries can join this database transaction.
    private val localCredentials = if (overrideStore == null) SqlDelightCredentialStore(queries) else null
    val credentials = overrideStore ?: requireNotNull(localCredentials)

    override suspend fun revision() = queries.migrationState().executeAsOne().let { MigrationRevision(it.revision, it.history_partial == 1L) }

    override suspend fun checkCredentialBudget(maxCount: Int, maxBytes: Int) {
        if (localCredentials != null) require(queries.migrationCredentialBudget { count, bytes ->
            count <= maxCount && (bytes ?: 0) <= maxBytes
        }.executeAsOne()) { "Wallet inventory exceeds the migration file limit" }
    }

    override suspend fun historyCount(): Int = checkedHistoryCount()

    private fun checkedHistoryCount(): Int = queries.migrationHistoryBudget { count, bytes ->
        checkMigrationHistoryBudget(count, bytes ?: 0)
    }.executeAsOne()

    override suspend fun historyPage(afterId: String?, limit: Int): List<JsonObject> {
        val page = if (afterId == null) queries.migrationHistory(limit.toLong())
            else queries.migrationHistoryAfter(afterId, limit.toLong())
        return page.executeAsList().map { Json.parseToJsonElement(it).jsonObject }
    }

    override suspend fun purgeHistory() = queries.transaction { queries.purgeMigrationHistory(); queries.markHistoryComplete() }

    private fun Migration_restore_items.decode(): MigrationItemRecord {
        val decoded = migrationJson.decodeFromString<JournalItem>(item)
        return MigrationItemRecord(id, document_id, decoded.copy(display = decoded.display.copy(id = id)), state, credential_id, session_id)
    }

    override suspend fun item(id: String) = queries.migrationItem(id).executeAsOneOrNull()?.decode()
    override suspend fun pendingItems() = queries.migrationItemsInState("Pending").executeAsList().map { it.decode() }
    override suspend fun itemsForDocument(documentId: String) = queries.migrationItemsForDocument(documentId).executeAsList().map { it.decode() }
    override suspend fun itemForSession(sessionId: String) = queries.migrationSessionItem(sessionId).executeAsOneOrNull()?.decode()

    private fun append(event: JsonObject, imported: Boolean) {
        val id = event.getValue("transactionIdentifier").jsonPrimitive.content
        val existing = queries.migrationHistoryById(id).executeAsOneOrNull()
        require(existing == null || Json.parseToJsonElement(existing) == event) { "A different history entry already uses this transaction ID" }
        if (existing == null) queries.appendMigrationHistory(id, event.toString(), if (imported) 1 else 0)
    }

    override suspend fun accept(revision: Long, history: List<JsonObject>?, items: List<SelectedMigrationItem>): Boolean = queries.transactionWithResult {
        var credentialsChanged = false
        require(queries.migrationState().executeAsOne().revision == revision) { "Wallet changed. Review the import again." }
        if (!history.isNullOrEmpty()) {
            history.forEach { append(it, imported = true) }
            checkedHistoryCount()
        }
        for ((row, credential) in items) {
            if (queries.migrationItem(row.id).executeAsOneOrNull() != null) continue
            if (credential != null && localCredentials != null) {
                localCredentials.storeInTransaction(credential)
                credentialsChanged = true
            }
            val stage = credential != null && localCredentials == null
            queries.insertMigrationItem(row.id, row.documentId,
                migrationJson.encodeToString(if (stage) row.item else row.item.copy(staged = null)),
                if (stage) "Staged" else row.state, row.credentialId)
        }
        credentialsChanged
    }

    override suspend fun recoverStaged(restore: suspend (MigrationItemRecord) -> MigrationDisposition): Boolean {
        val staged = queries.migrationItemsInState("Staged").executeAsList()
        if (staged.isEmpty()) return false
        val outcomes = staged.map { row -> row.decode().let { it to restore(it) } }
        // Keep every intent until all external writes have completed. A later open can safely repeat them.
        queries.transaction {
            for ((row, outcome) in outcomes) {
                queries.finishMigrationCredential(outcome.name, migrationJson.encodeToString(row.item.copy(staged = null)), row.id)
            }
        }
        return outcomes.any { it.second == MigrationDisposition.Restored }
    }

    override suspend fun beginVisit(itemId: String) = queries.transaction {
        val item = queries.migrationItem(itemId).executeAsOne()
        check(item.state == "Pending" && item.session_id == null) { "Resume the current issuer request" }
        queries.setMigrationVisit(itemId)
    }

    override suspend fun visitingItem() = queries.transactionWithResult {
        queries.migrationState().executeAsOne().visiting_item?.let { queries.migrationItem(it).executeAsOneOrNull()?.decode() }
    }

    override suspend fun releaseSession(session: String) {
        queries.releaseMigrationSession(session)
    }

    override suspend fun link(row: MigrationItemRecord, session: String, fromVisit: Boolean) = queries.transaction {
        if (fromVisit && queries.migrationState().executeAsOne().visiting_item != row.id) return@transaction
        queries.linkMigrationSession(session, row.id)
        check(queries.migrationItem(row.id).executeAsOne().session_id == session) { "Resume the current issuer request" }
        queries.clearMigrationVisit(row.id)
    }

    override suspend fun finishIssuance(credential: String, session: String) {
        queries.finishMigrationIssuance(credential, session)
    }

    override suspend fun deleteWithHistory(record: StoredCredential, event: JsonObject): Boolean {
        val id = record.id
        val original = record.originalValue() ?: return false
        if (localCredentials == null) {
            val pending = queries.transactionWithResult {
                queries.prepareOverrideDeletion(id, migrationDigest(original), event.toString())
                queries.overrideDeletion(id).executeAsOne()
            }
            return finishOverrideDeletion(pending)
        }
        return queries.transactionWithResult {
            val current = queries.selectCredentialById(id).executeAsOneOrNull() ?: return@transactionWithResult false
            if (current.serialized_credential != original) return@transactionWithResult false
            queries.deleteCredentialStatus(id)
            queries.deleteCredentialById(id)
            append(event, imported = false)
            true
        }
    }

    override suspend fun recoverOverrideDeletions(): Boolean {
        if (localCredentials != null) return false
        var removed = false
        while (true) {
            val next = queries.nextOverrideDeletion().executeAsOneOrNull() ?: return removed
            if (finishOverrideDeletion(next)) removed = true
        }
    }

    private suspend fun finishOverrideDeletion(pending: Pending_override_deletions): Boolean {
        val id = pending.credential_id
        val current = credentials.getCredential(id)
        val sameVersion = current == null || current.originalValue()?.let(::migrationDigest) == pending.fingerprint
        if (current != null && sameVersion) credentials.removeCredential(id)
        return queries.transactionWithResult {
            val outstanding = queries.overrideDeletion(id).executeAsOneOrNull()
            if (outstanding?.event != pending.event) return@transactionWithResult false
            if (sameVersion) append(Json.parseToJsonElement(pending.event).jsonObject, imported = false)
            queries.finishOverrideDeletion(id, pending.event)
            sameVersion
        }
    }
}
