package id.walt.wallet2.mobile.migration

import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.status.statusFingerprint
import id.walt.wallet2.persistence.db.Pending_override_deletions
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.persistence.db.Migration_restore_items
import id.walt.wallet2.persistence.db.WalletPersistenceQueries
import id.walt.wallet2.persistence.stores.SqlDelightCredentialStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class SqlMigrationStorage(private val queries: WalletPersistenceQueries, private val credentials: WalletCredentialStore) : MigrationStorage {
    override suspend fun revision() = queries.migrationState().executeAsOne().let { MigrationRevision(it.revision, it.history_partial == 1L) }

    override suspend fun checkCredentialBudget(maxCount: Int, maxBytes: Int) {
        if (credentials is SqlDelightCredentialStore) require(queries.migrationCredentialBudget { count, bytes ->
            count <= maxCount && (bytes ?: 0) <= maxBytes
        }.executeAsOne()) { "Wallet inventory exceeds the migration file limit" }
    }

    override suspend fun historyPage(afterId: String?, limit: Int): List<JsonObject> {
        val page = if (afterId == null) queries.migrationHistory(limit.toLong())
            else queries.migrationHistoryAfter(afterId, limit.toLong())
        return page.executeAsList().map { Json.parseToJsonElement(it).jsonObject }
    }

    override suspend fun purgeHistory() = queries.transaction { queries.purgeMigrationHistory(); queries.markHistoryComplete() }

    private fun Migration_restore_items.decode() = MigrationItemRecord(id, document_id, migrationJson.decodeFromString(item), state, credential_id, session_id)
    override suspend fun items() = queries.migrationItems().executeAsList().map { it.decode() }
    override suspend fun itemForSession(sessionId: String) = queries.migrationSessionItem(sessionId).executeAsOneOrNull()?.decode()

    private fun append(event: JsonObject, imported: Boolean) {
        val id = event.getValue("transactionIdentifier").jsonPrimitive.content
        val existing = queries.migrationHistoryById(id).executeAsOneOrNull()
        require(existing == null || Json.parseToJsonElement(existing) == event) { "A different history entry already uses this transaction ID" }
        if (existing == null) queries.appendMigrationHistory(id, event.toString(), if (imported) 1 else 0)
    }

    override suspend fun accept(revision: Long, document: String, history: List<JsonObject>?, items: List<SelectedMigrationItem>) = queries.transaction {
        require(queries.migrationState().executeAsOne().revision == revision) { "Wallet changed. Review the import again." }
        val historyCount = history?.size?.toLong() ?: queries.migrationReceipt(document).executeAsOneOrNull() ?: 0L
        history?.forEach { append(it, imported = true) }
        queries.putMigrationReceipt(document, historyCount)
        for ((row, credential) in items) {
            if (queries.migrationItem(row.id).executeAsOneOrNull() != null) continue
            val managed = credentials as? SqlDelightCredentialStore
            val restoreHere = managed != null && credential != null
            if (restoreHere) managed.storeInTransaction(credential)
            val retain = row.state == "Staged" && !restoreHere
            queries.insertMigrationItem(row.id, document, migrationJson.encodeToString(if (retain) row.item else row.item.copy(staged = null)),
                if (restoreHere) "Restored" else row.state, row.credentialId)
        }
    }

    override suspend fun finishStaged(row: MigrationItemRecord, state: String) {
        queries.finishMigrationCredential(state, migrationJson.encodeToString(row.item.copy(staged = null)), row.id)
    }

    override suspend fun beginVisit(itemId: String) = queries.transaction {
        val item = queries.migrationItem(itemId).executeAsOne()
        check(item.state == "Pending" && item.session_id == null) { "Resume the current issuer request" }
        queries.setMigrationVisit(itemId)
    }

    override suspend fun visitingItem() = queries.transactionWithResult {
        queries.migrationState().executeAsOne().visiting_item?.let { queries.migrationItem(it).executeAsOneOrNull()?.decode() }
    }

    override suspend fun releaseUnaccepted(session: String) {
        queries.releaseUnacceptedMigrationSession(session)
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
        if (credentials !is SqlDelightCredentialStore) {
            val pending = queries.transactionWithResult {
                queries.prepareOverrideDeletion(id, record.statusFingerprint(), event.toString())
                queries.overrideDeletion(id).executeAsOne()
            }
            return finishOverrideDeletion(pending)
        }
        return queries.transactionWithResult {
            val current = queries.selectCredentialById(id).executeAsOneOrNull() ?: return@transactionWithResult false
            if (current.serialized_credential != record.originalValue()) return@transactionWithResult false
            queries.deleteCredentialStatus(id)
            queries.deleteCredentialById(id)
            append(event, imported = false)
            true
        }
    }

    override suspend fun recoverOverrideDeletions() {
        if (credentials is SqlDelightCredentialStore) return
        while (true) finishOverrideDeletion(queries.nextOverrideDeletion().executeAsOneOrNull() ?: return)
    }

    private suspend fun finishOverrideDeletion(pending: Pending_override_deletions): Boolean {
        val id = pending.credential_id
        val current = credentials.getCredential(id)
        val sameVersion = current == null || current.statusFingerprint() == pending.fingerprint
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
