package id.walt.wallet2.mobile.persistence

import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.wallet2.data.HolderKeyBinding
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.status.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.time.Instant

@Serializable
private data class CredentialPayload(
    val signed: String, val format: String, val label: String?, val added: Long,
    val metadata: JsonObject?, val binding: HolderKeyBinding?,
) {
    suspend fun decode(id: String): StoredCredential {
        val credential = CredentialParser.detectAndParse(signed).second
        require(credential.format == format) { "Stored credential format mismatch" }
        return StoredCredential(id = id, credential = credential, label = label, addedAt = Instant.fromEpochMilliseconds(added),
            metadata = metadata, holderKeyBinding = binding)
    }
}

@Serializable
private data class StatusPayload(val evidence: CredentialStatusStoredRecord, val notice: CredentialStatusNoticeState?)

private fun DigitalCredential.original(): String =
    (this as? SelectivelyDisclosableVerifiableCredential)?.signedWithDisclosures?.takeIf { it.isNotBlank() }
        ?: signed?.takeIf { it.isNotBlank() } ?: credentialData.toString()

/** Credential and evidence writes participate in the same wallet transaction as history and selected import items. */
internal class HostCredentialStore(private val records: HostRecords) : WalletCredentialStore, CredentialStatusInventory {
    private fun credential(id: String) = WalletRecordKey("credentials", id)
    private fun status(id: String) = WalletRecordKey("credential-status", id)

    override suspend fun getCredential(id: String) = records.get(credential(id))?.let { Json.decodeFromString<CredentialPayload>(it).decode(id) }
    override suspend fun listCredentials() = records.entries("credentials").map { (id, value) -> Json.decodeFromString<CredentialPayload>(value).decode(id) }

    override suspend fun credentialsPage(afterId: String?, limit: Int): List<StoredCredential> {
        require(limit in 1..512)
        return records.page("credentials", afterId, limit).map { (id, value) -> Json.decodeFromString<CredentialPayload>(value).decode(id) }
    }

    override suspend fun addCredential(entry: StoredCredential) = records.transaction { store(this, entry) }
    suspend fun store(tx: HostRecords.Transaction, entry: StoredCredential) = with(tx) {
        val key = credential(entry.id)
        val signed = entry.credential.original()
        if (get(key)?.let { Json.decodeFromString<CredentialPayload>(it).signed } != signed) write(status(entry.id), null)
        write(key, Json.encodeToString(CredentialPayload(signed, entry.credential.format, entry.label,
            (entry.addedAt ?: Clock.System.now()).toEpochMilliseconds(), entry.metadata, entry.holderKeyBinding)))
        advanceInventoryRevision()
    }

    suspend fun matches(tx: HostRecords.Transaction, expected: StoredCredential): Boolean {
        val payload = tx.get(credential(expected.id)) ?: return false
        return Json.decodeFromString<CredentialPayload>(payload).signed == expected.credential.original()
    }

    override suspend fun removeCredential(id: String) = records.transaction { remove(this, id) }
    suspend fun remove(tx: HostRecords.Transaction, id: String): Boolean = with(tx) {
        if (get(credential(id)) == null) return false
        write(credential(id), null)
        write(status(id), null)
        advanceInventoryRevision()
        true
    }

    override suspend fun readCredentialStatusRecord(credentialId: String) =
        records.get(status(credentialId))?.let { Json.decodeFromString<StatusPayload>(it).evidence }

    override suspend fun readStatusInput(id: String): CredentialStatusInput? = statusInputs(listOf(id)).singleOrNull()

    override suspend fun statusPage(afterId: String?, limit: Int): List<CredentialStatusInput> {
        require(limit in 1..1001)
        return buildList {
            var cursor = afterId
            while (size < limit) {
                val remaining = limit - size
                val ids = records.page("credentials", cursor, remaining).map { it.first }
                addAll(statusInputs(ids))
                if (ids.size < remaining) break
                // An independent handle can delete a row between the page and its evidence snapshot.
                cursor = ids.last()
            }
        }
    }

    private suspend fun statusInputs(ids: List<String>): List<CredentialStatusInput> {
        if (ids.isEmpty()) return emptyList()
        val snapshot = records.snapshot(buildSet {
            for (id in ids) {
                add(credential(id))
                add(status(id))
            }
        })
        return ids.mapNotNull { id ->
            val original = snapshot[credential(id)] ?: return@mapNotNull null
            try {
                val saved = snapshot[status(id)]?.let { Json.decodeFromString<StatusPayload>(it) }
                CredentialStatusInput.Signed(Json.decodeFromString<CredentialPayload>(original).decode(id), saved?.evidence, saved?.notice)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                CredentialStatusInput.Unreadable(id)
            }
        }
    }

    override suspend fun acknowledgeStatusNotice(credentialId: String, version: String): Boolean = records.transaction {
        val key = status(credentialId)
        val saved = get(key)?.let { Json.decodeFromString<StatusPayload>(it) } ?: return@transaction false
        val notice = saved.notice?.takeIf { it.version == version && !it.acknowledged } ?: return@transaction false
        write(key, Json.encodeToString(saved.copy(notice = notice.copy(acknowledged = true))))
        true
    }

    override suspend fun compareAndSetCredentialStatus(credential: StoredCredential, expected: CredentialStatusStoredRecord?,
        updated: CredentialStatusStoredRecord): Boolean =
        compareAndSetCredentialStatusAndNotice(credential, expected, updated) { null } != CredentialStatusCommit.LOST

    override suspend fun compareAndSetCredentialStatusAndNotice(credential: StoredCredential, expected: CredentialStatusStoredRecord?,
        updated: CredentialStatusStoredRecord, transition: (CredentialStatusNoticeState?) -> CredentialStatusNoticeState?): CredentialStatusCommit {
        require(updated.revision != expected?.revision)
        require(updated.snapshot?.credentialFingerprint?.let { it == credential.statusFingerprint() } != false)
        return records.transaction {
            val signed = get(credential(credential.id))?.let { Json.decodeFromString<CredentialPayload>(it).signed }
            val key = status(credential.id)
            val previous = get(key)?.let { Json.decodeFromString<StatusPayload>(it) }
            if (signed != credential.credential.original() || previous?.evidence != expected) return@transaction CredentialStatusCommit.LOST
            val notice = transition(previous?.notice)
            write(key, Json.encodeToString(StatusPayload(updated, notice)))
            if (notice != null && !notice.acknowledged && notice.version != previous?.notice?.version) CredentialStatusCommit.NOTICE_CREATED
            else CredentialStatusCommit.COMMITTED
        }
    }
}

internal val inventoryRevisionKey = WalletRecordKey("migration", "revision")
internal suspend fun HostRecords.Transaction.advanceInventoryRevision() {
    write(inventoryRevisionKey, ((get(inventoryRevisionKey)?.toLong() ?: 0L) + 1).toString())
}
