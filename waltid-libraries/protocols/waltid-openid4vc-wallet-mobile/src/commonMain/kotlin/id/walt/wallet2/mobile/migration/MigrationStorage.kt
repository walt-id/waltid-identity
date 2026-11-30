package id.walt.wallet2.mobile.migration

import id.walt.wallet2.data.StoredCredential
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

internal data class MigrationRevision(val revision: Long, val partialHistory: Boolean)

/** A selected item remains addressable after restart even while its issuer is offline. */
@Serializable
internal data class MigrationItemRecord(
    val id: String, val documentId: String, val item: JournalItem, val state: String,
    val credentialId: String?, val sessionId: String? = null,
)

internal data class SelectedMigrationItem(val row: MigrationItemRecord, val credential: StoredCredential?)

/** Commit boundaries for changes to the inventory the user actually reviewed. */
internal interface MigrationStorage {
    suspend fun revision(): MigrationRevision
    suspend fun checkCredentialBudget(maxCount: Int, maxBytes: Int)
    suspend fun historyCount(): Int
    suspend fun historyPage(afterId: String?, limit: Int): List<JsonObject>
    suspend fun purgeHistory()
    suspend fun item(id: String): MigrationItemRecord?
    suspend fun itemsForDocument(documentId: String): List<MigrationItemRecord>
    suspend fun pendingItems(): List<MigrationItemRecord>
    suspend fun itemForSession(sessionId: String): MigrationItemRecord?
    /** Returns true when credentials were added in this commit. */
    suspend fun accept(revision: Long, history: List<JsonObject>?, items: List<SelectedMigrationItem>): Boolean
    /** Reconcile writes to a separately owned credential override before committing their outcomes together. */
    suspend fun recoverStaged(restore: suspend (MigrationItemRecord) -> MigrationDisposition): Boolean = false
    suspend fun beginVisit(itemId: String)
    suspend fun visitingItem(): MigrationItemRecord?
    suspend fun releaseSession(session: String)
    suspend fun link(row: MigrationItemRecord, session: String, fromVisit: Boolean = false)
    suspend fun finishIssuance(credential: String, session: String)
    suspend fun deleteWithHistory(record: StoredCredential, event: JsonObject): Boolean
    suspend fun recoverOverrideDeletions(): Boolean = false
}
