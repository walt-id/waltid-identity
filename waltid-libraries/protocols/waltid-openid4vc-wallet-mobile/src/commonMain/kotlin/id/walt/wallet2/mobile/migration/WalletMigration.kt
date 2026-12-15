package id.walt.wallet2.mobile.migration

import id.walt.wallet2.history.HistoryFacts
import id.walt.wallet2.history.HistoryOutcome
import id.walt.wallet2.history.WalletHistoryEvent
import id.walt.wallet2.history.markMigrationReissuance
import id.walt.wallet2.mobile.history.SqlWalletHistory
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletCredentialIdIndex
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletWriter
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.issuance.CredentialReceiptTrust
import id.walt.wallet2.persistence.db.Migration_restore_items
import id.walt.wallet2.persistence.db.WalletPersistenceQueries
import id.walt.wallet2.persistence.stores.SqlDelightCredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.Source
import kotlinx.io.Sink
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Owns the one current review and the SQLCipher commit point for this open wallet. */
internal class WalletMigration(
    private val queries: WalletPersistenceQueries,
    hostCredentials: WalletCredentialStore?,
    profiles: List<MigrationCredentialProfile>,
    receiptTrust: CredentialReceiptTrust?,
    private val writer: WalletWriter,
    val log: SqlWalletHistory,
) {
    private val localCredentials = if (hostCredentials == null) SqlDelightCredentialStore(queries) else null
    val credentials = hostCredentials ?: checkNotNull(localCredentials)
    private val inventory = MigrationInventory(profiles, receiptTrust)
    private val hasIssuerProfiles = profiles.isNotEmpty()
    private val mutex = Mutex()
    private var exporting: Pair<String, Revision>? = null
    private var importing: ImportSnapshot? = null

    private data class Revision(val sql: Long, val credentials: String)
    private data class Snapshot(val records: List<StoredCredential>, val bytes: Long, val revision: Revision)
    private data class ImportSnapshot(val token: String, val documentId: String, val revision: Revision,
                                      val history: List<JsonObject>, val items: List<JournalItem>)

    private sealed class ImportWrite(val state: MigrationDisposition) {
        class Store(val credential: StoredCredential) : ImportWrite(MigrationDisposition.Restored)
        data object Queue : ImportWrite(MigrationDisposition.Pending)
        data object Skip : ImportWrite(MigrationDisposition.Skipped)
        data object Conflict : ImportWrite(MigrationDisposition.Conflict)
    }

    suspend fun reviewExport(wallet: Wallet): MigrationExportReview = withContext(Dispatchers.Default) {
        mutex.withLock {
            val snapshot = snapshot()
            val token = Uuid.random().toString()
            val items = snapshot.records.map { inventory.describe(it).item.forReview(token) }
            val count = queries.migrationHistoryCount().executeAsOne().toInt()
            checkRevision(snapshot.revision)
            exporting = token to snapshot.revision
            MigrationExportReview(token, items, count, wallet)
        }
    }

    suspend fun export(review: MigrationExportReview, requested: Set<String>, password: CharArray, sink: Sink, includeHistory: Boolean) {
        val ids = selectedIds(review.token, requested)
        val data = withContext(Dispatchers.Default) { mutex.withLock {
            val snapshot = snapshot()
            require(exporting == review.token to snapshot.revision) { "Wallet changed. Review the export again." }
            val entries = snapshot.records.map { inventory.describe(it) }
            require(ids.all { id -> entries.any { it.item.id == id && it.value != null } }) { "Review the selected credential values again" }
            val history = if (includeHistory) {
                requireHistoryFits()
                history()
            } else emptyList()
            checkRevision(snapshot.revision)
            MigrationData(history, entries.filterNot { it.item.id in ids }.mapNotNull { it.reference },
                entries.filter { it.item.id in ids }.mapNotNull { it.value })
        } }
        val bytes = migrationJson.encodeToString(data).encodeToByteArray()
        try { MigrationDocument.write(bytes, password, sink) } finally { bytes.fill(0) }
    }

    suspend fun preview(wallet: Wallet, source: Source, password: CharArray): MigrationImportReview = withContext(Dispatchers.Default) {
        val bytes = MigrationDocument.read(source, password)
        val document = try {
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            requireJsonDepth(text)
            migrationJson.decodeFromString<MigrationData>(text)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw IllegalArgumentException("The unlocked file contains unsupported wallet data") }
        finally { bytes.fill(0) }
        require(document.listOfCredentials.size + document.nonDeviceBoundCredentials.size <= maxCredentials &&
            document.transactionLog.size <= maxEvents) { "Migration inventory exceeds the supported size" }
        val events = document.transactionLog
        validateMigrationHistory(events)
        val documentId = migrationDigest(migrationJson.encodeToString(document))
        val items = buildList {
            document.listOfCredentials.forEachIndexed { index, ref ->
                val profile = inventory.issuerFor(ref)
                val display = MigrationItem("$documentId/reference-$index", ref.credentialIdentifier,
                    profile?.issuerName ?: (ref.issuerName as? JsonPrimitive)?.contentOrNull,
                    if (profile != null) MigrationAction.RequestFromIssuer else MigrationAction.Unavailable)
                add(JournalItem(display, ref))
            }
            document.nonDeviceBoundCredentials.forEachIndexed { index, value ->
                val profile = inventory.prepare(value)?.profile
                val display = MigrationItem("$documentId/value-$index", profile?.credentialType ?: value.format,
                    profile?.issuerName, if (profile == null) MigrationAction.Unavailable else MigrationAction.RestoreFromFile)
                add(JournalItem(display, staged = value))
            }
        }
        mutex.withLock {
            val token = Uuid.random().toString()
            importing = ImportSnapshot(token, documentId, snapshot().revision, events, items)
            MigrationImportReview(token, items.map { it.display.forReview(token) }, events.size, wallet)
        }
    }

    suspend fun discard(token: String) = mutex.withLock { if (importing?.token == token) importing = null }
    fun close() { importing = null; exporting = null; log.close() }

    suspend fun apply(wallet: Wallet, review: MigrationImportReview, itemIds: Set<String>, restoreHistory: Boolean): MigrationRestore {
        var credentialsChanged = false
        val restore = withContext(Dispatchers.Default) { mutex.withLock { writer.acquire().use {
            val reviewed = requireNotNull(importing?.takeIf { it.token == review.token }) { "Open and review the file again" }
            val selected = selectedIds(review.token, itemIds)
            require(selected.all { id -> reviewed.items.any { it.display.id == id && it.display.action != MigrationAction.Unavailable } }) {
                "Choose available items from this review"
            }
            val before = snapshot()
            require(before.revision == reviewed.revision) { "Wallet changed. Review the import again." }
            val known = before.records.toMutableList()
            // Only issuer requests survive an attempt. A fresh consent always checks the current store.
            val writes = reviewed.items.filter { it.display.id in selected }.associateWith { item ->
                val value = item.staged ?: return@associateWith ImportWrite.Queue
                val credential = inventory.prepare(value)?.stored ?: error("Credential trust changed. Review the file again.")
                val identity = credential.migrationIdentity()
                val existing = known.firstOrNull {
                    it.id == credential.id || it.originalValue() == value.credential || (identity != null && it.migrationIdentity() == identity)
                }
                when {
                    existing == null -> {
                        known += credential
                        ImportWrite.Store(credential.copy(addedAt = Clock.System.now()))
                    }
                    existing.originalValue() == value.credential -> ImportWrite.Skip
                    else -> ImportWrite.Conflict
                }
            }
            currentCoroutineContext().ensureActive()
            val historyResult = queries.transactionWithResult {
                checkRevision(before.revision)
                val history = if (restoreHistory) {
                    var added = 0
                    var suppressed = 0
                    for (event in reviewed.history) {
                        when (log.appendPortable(event, imported = true)) {
                            SqlWalletHistory.Merge.Added -> added++
                            SqlWalletHistory.Merge.Suppressed -> suppressed++
                            SqlWalletHistory.Merge.AlreadyPresent -> Unit
                        }
                    }
                    requireHistoryFits()
                    MigrationHistoryResult(added, reviewed.history.size - added - suppressed, suppressed)
                } else null
                var count = before.records.size
                var bytes = before.bytes
                for ((item, write) in writes) {
                    val credential = (write as? ImportWrite.Store)?.credential
                    if (credential != null) {
                        bytes += credential.migrationSize()
                        require(++count <= maxCredentials && bytes <= MigrationDocument.maxPlaintext) {
                            "Selected credentials exceed the destination inventory limit"
                        }
                        localCredentials?.storeInTransaction(credential)
                    }
                    val stage = credential != null && localCredentials == null
                    // A retry can reach the same staged write before the next wallet open.
                    if ((stage || write == ImportWrite.Queue) && queries.migrationItem(item.display.id).executeAsOneOrNull() == null) {
                        queries.insertMigrationItem(item.display.id, reviewed.documentId, migrationJson.encodeToString(item),
                            if (stage) "Staged" else write.state.name, credential?.id)
                    }
                }
                history
            }
            importing = null
            val completed = finishStaged()
            credentialsChanged = MigrationDisposition.Restored in completed.values ||
                (localCredentials != null && writes.values.any { it is ImportWrite.Store })
            val results = reviewed.items.map { item ->
                val id = item.display.id
                val disposition = when (val write = writes[item]) {
                    null -> MigrationDisposition.Skipped
                    ImportWrite.Queue -> MigrationDisposition.valueOf(queries.migrationItem(id).executeAsOne().state)
                    is ImportWrite.Store -> completed[id] ?: write.state
                    else -> write.state
                }
                MigrationItemResult(item.display, disposition)
            }
            MigrationRestore(reviewed.documentId, results, wallet, historyResult)
        } } }
        if (credentialsChanged) wallet.notifyCredentialInventoryChanged()
        return restore
    }

    /** The host credential store may have accepted a write just before process death. */
    suspend fun recover() = mutex.withLock {
        queries.migrationItemsInState("Pending").executeAsList().mapNotNull { it.session_id }.distinct()
            .forEach { log.markMigrationReissuance(it) }
        if (localCredentials != null || (queries.pendingOverrideDeletions().executeAsList().isEmpty() &&
                queries.migrationItemsInState("Staged").executeAsList().isEmpty())) return@withLock false
        writer.acquire().use {
            val removed = reconcileDeletions()
            MigrationDisposition.Restored in finishStaged().values || removed
        }
    }

    // An erase can itself be interrupted. Never replay a staged write after erasure has begun.
    fun forgetPendingWork() = queries.transaction {
        queries.clearMigrationItems()
        queries.clearOverrideDeletions()
    }

    private suspend fun finishStaged(): Map<String, MigrationDisposition> {
        val staged = queries.migrationItemsInState("Staged").executeAsList()
        if (staged.isEmpty()) return emptyMap()
        val outcomes = staged.associate { row ->
            val value = requireNotNull(row.item().staged)
            val existing = credentials.getCredential(requireNotNull(row.credential_id))
            val restored = if (existing != null) existing.originalValue() == value.credential else {
                val record = inventory.prepare(value)
                if (record == null) false else {
                    credentials.addCredential(record.stored.copy(addedAt = Clock.System.now()))
                    true
                }
            }
            row.id to if (restored) MigrationDisposition.Restored else MigrationDisposition.Conflict
        }
        // Keep every row recoverable until all host writes have completed.
        queries.transaction {
            for (row in staged) queries.clearStagedCredential(requireNotNull(row.credential_id))
        }
        return outcomes
    }

    suspend fun pending(wallet: Wallet): List<MigrationRestore> = mutex.withLock {
        reconcile()
        queries.migrationItemsInState("Pending").executeAsList().groupBy { it.document_id }.map { (id, rows) ->
            MigrationRestore(id, rows.map { MigrationItemResult(it.item().display, MigrationDisposition.Pending) }, wallet)
        }
    }

    suspend fun next(wallet: Wallet, documentId: String): MigrationReissuanceStep = mutex.withLock {
        reconcile()
        var row = nextRow(documentId)
        while (row != null) {
            val session = row.session_id
            if (session == null) {
                val item = row.item()
                return@withLock if (item.reference?.let(inventory::issuerFor) == null)
                    MigrationReissuanceStep.Unavailable(item.display)
                else MigrationReissuanceStep.VisitIssuer(item.display, wallet, documentId)
            }
            wallet.migrationIssuanceStep(session)?.let { return@withLock it }
            // Issuance stores its result before removing its session. Check for that save before releasing the link.
            reconcile()
            queries.releaseMigrationSession(session)
            row = nextRow(documentId)
        }
        MigrationReissuanceStep.Complete
    }

    suspend fun beginVisit(documentId: String, itemId: String): String = mutex.withLock {
        val row = requireNotNull(nextRow(documentId)) { "The request has already completed" }
        val item = row.item()
        require(row.session_id == null && item.display.id == itemId) { "Resume the current issuer request" }
        val profile = requireNotNull(item.reference?.let(inventory::issuerFor)) { "Issuer registration is unavailable" }
        queries.transaction {
            val current = queries.migrationItem(row.id).executeAsOne()
            check(current.state == "Pending" && current.session_id == null) { "Resume the current issuer request" }
            queries.setMigrationVisit(row.id)
        }
        profile.supplyPointURL
    }

    /** A normal deep link can return from the browser after the process has restarted. */
    suspend fun correlateVisit(session: IssuanceSession) = mutex.withLock {
        val id = queries.migrationState().executeAsOne().visiting_item ?: return@withLock
        val row = queries.migrationItem(id).executeAsOneOrNull() ?: return@withLock
        if (row.state == "Pending" && row.session_id == null && matches(session, row.item())) {
            link(session, row, fromVisit = true)
            if (queries.migrationItem(row.id).executeAsOneOrNull()?.session_id == session.id.value)
                log.markMigrationReissuance(session.id.value)
        }
    }

    private fun matches(session: IssuanceSession, item: JournalItem): Boolean {
        val ref = item.reference ?: return false
        val profile = inventory.issuerFor(ref) ?: return false
        val credential = session.offer.credentials.singleOrNull() ?: return false
        return session.offer.issuer.identifier == profile.authority.credentialIssuer &&
            credential.format == ref.format && (credential.vct ?: credential.doctype) == ref.credentialIdentifier
    }

    private fun link(session: IssuanceSession, row: Migration_restore_items, fromVisit: Boolean = false) = queries.transaction {
        if (fromVisit && queries.migrationState().executeAsOne().visiting_item != row.id) return@transaction
        queries.linkMigrationSession(session.id.value, row.id)
        check(queries.migrationItem(row.id).executeAsOne().session_id == session.id.value) { "Resume the current issuer request" }
        queries.clearMigrationVisit(row.id)
    }

    suspend fun submitOffer(wallet: Wallet, documentId: String, itemId: String, offer: IssuanceRequest): IssuanceSession = mutex.withLock {
        val row = requireNotNull(nextRow(documentId)) { "This issuer request has completed" }
        val item = row.item()
        require(item.display.id == itemId && row.session_id == null) { "Resume the current issuer request" }
        val session = wallet.startUnlinkedIssuance(offer)
        try {
            require(matches(session, item)) { "This issuer offer does not match the selected credential" }
            link(session, row)
        } catch (failure: Throwable) {
            withContext(kotlinx.coroutines.NonCancellable) { wallet.cancelIssuance(session.id) }
            throw failure
        }
        log.markMigrationReissuance(session.id.value)
        session
    }

    private fun nextRow(documentId: String): Migration_restore_items? = queries.migrationItemsForDocument(documentId).executeAsList()
        .filter { it.state == "Pending" }
        .minByOrNull { if (it.item().reference?.issuerType == "PIDProvider") 0 else 1 }

    private suspend fun reconcile() {
        val active = queries.migrationItemsInState("Pending").executeAsList().filter { it.session_id != null }
            .associateBy { it.session_id }
        if (active.isEmpty()) return
        credentials.listCredentials().collect { record ->
            val session = (record.metadata?.get("walt.id:issuance-session") as? JsonPrimitive)?.content ?: return@collect
            val row = active[session] ?: return@collect
            val ref = row.item().reference ?: return@collect
            val expected = inventory.issuerFor(ref) ?: return@collect
            if (inventory.describe(record).reference?.let(inventory::issuerFor) == expected)
                queries.finishMigrationIssuance(record.id, session)
        }
    }

    suspend fun verifyIssuance(sessionId: String, record: StoredCredential) {
        val row = queries.migrationSessionItem(sessionId).executeAsOneOrNull() ?: return
        val ref = requireNotNull(row.item().reference)
        require(inventory.authenticatesIssuedCredential(record, ref)) { "The credential does not match the selected issuer request" }
    }

    suspend fun deleteCredential(id: String): Boolean = mutex.withLock {
        writer.acquire().use { deleteWithHistory(id) }
    }

    private suspend fun deleteWithHistory(id: String): Boolean {
        if (localCredentials == null) {
            reconcileDeletions()
            // The host can commit an import and then throw. A later delete must win on restart.
            queries.clearStagedCredential(id)
        }
        // Deleting by ID must work even when a damaged credential can no longer be decoded.
        val expected = localCredentials?.let { queries.selectCredentialById(id).executeAsOneOrNull() ?: return false }
        if (expected == null && !hostContains(id)) return false
        val ref = if (!hasIssuerProfiles) null else {
            val record = try {
                credentials.getCredential(id) ?: return false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Existence was established independently. Omit issuer attribution if decoding fails.
                null
            }
            record?.let { inventory.describe(it).reference }
        }
        val event = if (ref == null) {
            WalletHistoryEvent(type = "CredentialDeletion", facts = HistoryFacts(HistoryOutcome.Completed)).portable()
        } else buildJsonObject {
            put("transactionIdentifier", Uuid.random().toString())
            put("time", Clock.System.now().toString())
            put("transactionType", "CredentialDeletion")
            put("transactionResult", "Completed")
            putJsonObject("credentialDeletion") {
                put("credentialIdentifier", ref.credentialIdentifier)
                put("credentialIssuerIdentifier", ref.issuerIdentifier)
                put("credentialIssuerName", ref.issuerName)
            }
        }
        if (localCredentials != null) return queries.transactionWithResult {
            val current = queries.selectCredentialById(id).executeAsOneOrNull() ?: return@transactionWithResult false
            if (current != expected) return@transactionWithResult false
            queries.deleteCredentialStatus(id)
            queries.deleteCredentialById(id)
            log.appendPortable(event, imported = false)
            true
        }
        queries.prepareOverrideDeletion(id, event.toString())
        val removed = credentials.removeCredential(id)
        finishDeletion(id, event, removed)
        return removed
    }

    private suspend fun hostContains(id: String): Boolean =
        if (credentials is WalletCredentialIdIndex) id in credentials.orderedCredentialIds()
        else credentials.getCredential(id) != null

    // Only reconcile the receipt. An ID can now refer to a replacement with different disclosures.
    // Removing any surviving record requires fresh consent, even if its signed issuer JWT matches.
    private suspend fun reconcileDeletions(): Boolean {
        var changed = false
        for (pending in queries.pendingOverrideDeletions().executeAsList()) {
            val absent = !hostContains(pending.credential_id)
            finishDeletion(pending.credential_id, Json.parseToJsonElement(pending.event).jsonObject, absent)
            changed = changed || absent
        }
        return changed
    }

    private fun finishDeletion(id: String, event: JsonObject, removed: Boolean) = queries.transaction {
        if (removed) log.appendPortable(event, imported = false)
        queries.finishOverrideDeletion(id)
    }

    private fun requireHistoryFits() = queries.migrationHistoryBudget { count, bytes ->
        require(count <= maxEvents && emptyDocumentBytes + (bytes ?: 0) + (count - 1).coerceAtLeast(0) <= MigrationDocument.maxPlaintext) {
            "Wallet history exceeds the migration file limit"
        }
    }.executeAsOne()

    fun history(): List<JsonObject> = queries.transactionWithResult {
        queries.migrationHistory().executeAsList().map(log::verifiedPortable)
    }

    suspend fun exportHistory(password: CharArray, destination: Sink) = withContext(Dispatchers.Default) {
        val bytes = mutex.withLock {
            val start = queries.migrationState().executeAsOne().revision
            requireHistoryFits()
            val entries = history()
            require(queries.migrationState().executeAsOne().revision == start) { "Wallet history changed. Start the export again." }
            JsonArray(entries).toString().encodeToByteArray()
        }
        try { MigrationDocument.write(bytes, password, destination) } finally { bytes.fill(0) }
    }

    fun purgeHistory() = log.purgeAll()

    private suspend fun snapshot(): Snapshot {
        val start = queries.migrationState().executeAsOne()
        if (localCredentials != null) {
            require(queries.migrationCredentialBudget { count, bytes -> count <= maxCredentials && (bytes ?: 0) <= MigrationDocument.maxPlaintext }.executeAsOne()) {
                "Wallet inventory exceeds the migration file limit"
            }
        }
        val records = mutableListOf<StoredCredential>()
        var bytes = 0L
        credentials.listCredentials().collect { entry ->
            bytes += entry.migrationSize()
            require(records.size < maxCredentials && bytes <= MigrationDocument.maxPlaintext) { "Wallet inventory exceeds the migration file limit" }
            records += entry
        }
        require(queries.migrationState().executeAsOne() == start) { "Wallet changed. Review the wallet again." }
        val ids = records.sortedBy { it.id }.map { record -> listOf(record.id, record.originalValue(),
            record.holderKeyBinding?.let { migrationJson.encodeToString(it) }, record.metadata?.toString(), record.credential.credentialData.toString()).map { migrationDigest(it.orEmpty()) }.joinToString() }
        return Snapshot(records, bytes, Revision(start.revision, migrationDigest(ids.joinToString())))
    }

    private fun checkRevision(revision: Revision) {
        require(queries.migrationState().executeAsOne().revision == revision.sql) { "Wallet changed. Review the wallet again." }
    }

    private fun StoredCredential.migrationSize(): Int =
        (originalValue() ?: credential.credentialData.toString()).encodeToByteArray().size

    private fun Migration_restore_items.item(): JournalItem {
        val decoded = migrationJson.decodeFromString<JournalItem>(item)
        return decoded.copy(display = decoded.display.copy(id = id))
    }

    private fun MigrationItem.forReview(token: String) = copy(id = "$token/$id")

    private fun selectedIds(token: String, ids: Set<String>): Set<String> = ids.mapTo(mutableSetOf()) { id ->
        require(id.startsWith("$token/")) { "Choose items from the current review" }
        id.substring(token.length + 1)
    }

    private companion object {
        const val maxCredentials = 512
        const val maxEvents = 8192
        val emptyDocumentBytes = migrationJson.encodeToString(MigrationData(emptyList(), emptyList(), emptyList())).length
    }
}

/** Bounds parser recursion before constructing JSON objects or passing individual signed credentials to parsers. */
private fun requireJsonDepth(text: String) {
    var depth = 0
    var quoted = false
    var escaped = false
    for (ch in text) {
        when {
            escaped -> escaped = false
            quoted && ch == '\\' -> escaped = true
            ch == '"' -> quoted = !quoted
            !quoted && (ch == '{' || ch == '[') -> require(++depth <= 48)
            !quoted && (ch == '}' || ch == ']') -> require(--depth >= 0)
        }
    }
}
