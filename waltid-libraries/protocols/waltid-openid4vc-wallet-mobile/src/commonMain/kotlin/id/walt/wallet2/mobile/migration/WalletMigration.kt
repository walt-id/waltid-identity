package id.walt.wallet2.mobile.migration

import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.accessCredentialStore
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.issuance.CredentialReceiptTrust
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

/** Owns the one current review and the persistent commit point for this open wallet. */
internal class WalletMigration(
    private val storage: MigrationStorage,
    private val credentials: WalletCredentialStore,
    profiles: List<MigrationCredentialProfile>,
    private val receiptTrust: CredentialReceiptTrust?,
) {
    private val inventory = MigrationInventory(profiles)
    private val mutex = Mutex()
    private var exporting: Pair<String, Revision>? = null
    private var importing: ImportSnapshot? = null

    private data class Revision(val generation: Long, val credentials: String)
    private data class Snapshot(val records: List<StoredCredential>, val bytes: Long, val revision: Revision, val partialHistory: Boolean)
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
            val count = storage.historyCount()
            checkRevision(snapshot.revision)
            exporting = token to snapshot.revision
            MigrationExportReview(token, items, count, snapshot.partialHistory, wallet)
        }
    }

    suspend fun export(review: MigrationExportReview, requested: Set<String>, password: CharArray, sink: Sink) {
        val ids = selectedIds(review.token, requested)
        val data = withContext(Dispatchers.Default) { mutex.withLock {
            val snapshot = snapshot()
            require(exporting == review.token to snapshot.revision) { "Wallet changed. Review the export again." }
            val entries = snapshot.records.map { inventory.describe(it) }
            require(ids.all { id -> entries.any { it.item.id == id && it.value != null } }) { "Review the selected credential values again" }
            val history = history()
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
    fun close() { importing = null; exporting = null }

    suspend fun apply(wallet: Wallet, review: MigrationImportReview, itemIds: Set<String>, restoreHistory: Boolean): MigrationRestore {
        var credentialsChanged = false
        val restore = withContext(Dispatchers.Default) { mutex.withLock {
            val reviewed = requireNotNull(importing?.takeIf { it.token == review.token }) { "Open and review the file again" }
            val selected = selectedIds(review.token, itemIds)
            require(selected.all { id -> reviewed.items.any { it.display.id == id && it.display.action != MigrationAction.Unavailable } }) {
                "Choose available items from this review"
            }
            val before = snapshot()
            require(before.revision == reviewed.revision) { "Wallet changed. Review the import again." }
            val known = before.records.toMutableList()
            val writes = reviewed.items.filter { it.display.id in selected &&
                storage.item(it.display.id) == null }.associateWith { item ->
                val value = item.staged ?: return@associateWith ImportWrite.Queue
                val credential = inventory.prepare(value)?.stored ?: error("Credential trust changed. Review the file again.")
                require(receiptTrust?.permitsRegistration(credential) != false) { "Destination issuer trust changed" }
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
            var count = before.records.size
            var bytes = before.bytes
            val items = writes.map { (item, write) ->
                val credential = (write as? ImportWrite.Store)?.credential
                if (credential != null) {
                    bytes += credential.migrationSize()
                    require(++count <= maxCredentials && bytes <= MigrationDocument.maxPlaintext) {
                        "Selected credentials exceed the destination inventory limit"
                    }
                }
                val row = MigrationItemRecord(item.display.id, reviewed.documentId, item, write.state.name, credential?.id)
                SelectedMigrationItem(row, credential)
            }
            val added = storage.accept(before.revision.generation, reviewed.history.takeIf { restoreHistory }, items)
            importing = null
            val recovered = finishStaged()
            credentialsChanged = added || recovered
            receipt(wallet, reviewed.documentId, reviewed.items.filter { it.display.id !in selected }.map { it.display })
        } }
        if (credentialsChanged) wallet.notifyCredentialInventoryChanged()
        return restore
    }

    /** The host credential store may have accepted a write just before process death. */
    suspend fun recover(): Boolean = mutex.withLock {
        val removed = storage.recoverOverrideDeletions()
        val restored = finishStaged()
        removed || restored
    }

    private suspend fun finishStaged(): Boolean = storage.recoverStaged { row ->
        val value = requireNotNull(row.item.staged)
        val existing = credentials.getCredential(requireNotNull(row.credentialId))
        when {
            existing != null -> if (existing.originalValue() == value.credential) MigrationDisposition.Restored else MigrationDisposition.Conflict
            else -> {
                val record = inventory.prepare(value)
                if (record == null || receiptTrust?.permitsRegistration(record.stored) == false) MigrationDisposition.Conflict else {
                    credentials.addCredential(record.stored.copy(addedAt = Clock.System.now()))
                    MigrationDisposition.Restored
                }
            }
        }
    }

    suspend fun pending(wallet: Wallet): List<MigrationRestore> = mutex.withLock {
        reconcile()
        storage.pendingItems().map { it.documentId }.distinct().map { receipt(wallet, it) }
    }

    private suspend fun receipt(wallet: Wallet, documentId: String, omitted: List<MigrationItem> = emptyList()): MigrationRestore {
        val results = storage.itemsForDocument(documentId)
            .map { MigrationItemResult(it.item.display, MigrationDisposition.valueOf(it.state)) }
        val recorded = results.mapTo(mutableSetOf()) { it.item.id }
        return MigrationRestore(documentId, results + omitted.filterNot { it.id in recorded }.map {
            MigrationItemResult(it, MigrationDisposition.Skipped)
        }, wallet)
    }

    suspend fun next(wallet: Wallet, documentId: String): MigrationReissuanceStep = mutex.withLock {
        reconcile()
        var row = nextRow(documentId)
        while (row != null) {
            val session = row.sessionId
            if (session == null) {
                val item = row.item
                return@withLock if (item.reference?.let(inventory::issuerFor) == null)
                    MigrationReissuanceStep.Unavailable(item.display)
                else MigrationReissuanceStep.VisitIssuer(item.display, wallet, documentId)
            }
            wallet.migrationIssuanceStep(session)?.let { return@withLock it }
            // Issuance stores its result before removing its session. Check for that save before releasing the link.
            reconcile()
            storage.releaseSession(session)
            row = nextRow(documentId)
        }
        MigrationReissuanceStep.Complete
    }

    suspend fun beginVisit(documentId: String, itemId: String): String = mutex.withLock {
        val row = requireNotNull(nextRow(documentId)) { "The request has already completed" }
        val item = row.item
        require(row.sessionId == null && item.display.id == itemId) { "Resume the current issuer request" }
        val profile = requireNotNull(item.reference?.let(inventory::issuerFor)) { "Issuer registration is unavailable" }
        storage.beginVisit(row.id)
        profile.supplyPointURL
    }

    /** A normal deep link can return from the browser after the process has restarted. */
    suspend fun correlateVisit(session: IssuanceSession) = mutex.withLock {
        val row = storage.visitingItem() ?: return@withLock
        if (row.state == "Pending" && row.sessionId == null && matches(session, row.item)) {
            storage.link(row, session.id.value, fromVisit = true)
        }
    }

    private fun matches(session: IssuanceSession, item: JournalItem): Boolean {
        val ref = item.reference ?: return false
        val profile = inventory.issuerFor(ref) ?: return false
        val credential = session.offer.credentials.singleOrNull() ?: return false
        return session.offer.issuer.identifier == profile.authority.credentialIssuer &&
            credential.format == ref.format && (credential.vct ?: credential.doctype) == ref.credentialIdentifier
    }

    suspend fun submitOffer(wallet: Wallet, documentId: String, itemId: String, offer: IssuanceRequest): IssuanceSession = mutex.withLock {
        val row = requireNotNull(nextRow(documentId)) { "This issuer request has completed" }
        val item = row.item
        require(item.display.id == itemId && row.sessionId == null) { "Resume the current issuer request" }
        val session = wallet.startUnlinkedIssuance(offer)
        try {
            require(matches(session, item)) { "This issuer offer does not match the selected credential" }
            storage.link(row, session.id.value)
            session
        } catch (failure: Throwable) {
            withContext(kotlinx.coroutines.NonCancellable) { wallet.cancelIssuance(session.id) }
            throw failure
        }
    }

    private suspend fun nextRow(documentId: String): MigrationItemRecord? = storage.itemsForDocument(documentId)
        .filter { it.state == "Pending" }
        .minByOrNull { if (it.item.reference?.issuerType == "PIDProvider") 0 else 1 }

    private suspend fun reconcile() {
        val active = storage.pendingItems().filter { it.sessionId != null }
            .associateBy { it.sessionId }
        if (active.isEmpty()) return
        credentials.listCredentials().collect { record ->
            val session = (record.metadata?.get("walt.id:issuance-session") as? JsonPrimitive)?.content ?: return@collect
            val row = active[session] ?: return@collect
            val ref = row.item.reference ?: return@collect
            val expected = inventory.issuerFor(ref) ?: return@collect
            if (inventory.describe(record).reference?.let(inventory::issuerFor) == expected)
                storage.finishIssuance(record.id, session)
        }
    }

    suspend fun verifyIssuance(sessionId: String, record: StoredCredential) {
        val row = storage.itemForSession(sessionId) ?: return
        val ref = requireNotNull(row.item.reference)
        require(inventory.authenticatesIssuedCredential(record, ref)) { "The credential does not match the selected issuer request" }
    }

    suspend fun deleteCredential(id: String): Boolean = mutex.withLock {
        val record = accessCredentialStore { credentials.getCredential(id) } ?: return@withLock false
        val ref = inventory.describe(record).reference
            ?: return@withLock accessCredentialStore { credentials.removeCredential(id) }
        val event = buildJsonObject {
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
        accessCredentialStore { storage.deleteWithHistory(record, event) }
    }

    suspend fun historyPage(afterId: String?, limit: Int): List<JsonObject> {
        require(limit in 1..512)
        return storage.historyPage(afterId, limit)
    }

    suspend fun history(): List<JsonObject> = buildList {
        storage.historyCount()
        var after: String? = null
        var bytes = 0L
        do {
            val page = storage.historyPage(after, 64)
            for (event in page) {
                bytes += event.toString().encodeToByteArray().size
                checkMigrationHistoryBudget((size + 1).toLong(), bytes)
                add(event)
                after = event.requiredString("transactionIdentifier")
            }
        } while (page.size == 64)
    }

    suspend fun purgeHistory() = storage.purgeHistory()

    private suspend fun snapshot(): Snapshot {
        val start = storage.revision()
        storage.checkCredentialBudget(maxCredentials, MigrationDocument.maxPlaintext)
        val records = mutableListOf<StoredCredential>()
        var bytes = 0L
        credentials.listCredentials().collect { entry ->
            bytes += entry.migrationSize()
            require(records.size < maxCredentials && bytes <= MigrationDocument.maxPlaintext) { "Wallet inventory exceeds the migration file limit" }
            records += entry
        }
        require(storage.revision() == start) { "Wallet changed. Review the wallet again." }
        val ids = records.sortedBy { it.id }.map { record -> listOf(record.id, record.originalValue(),
            record.holderKeyBinding?.toString(), record.metadata?.toString(), record.credential.credentialData.toString()).map { migrationDigest(it.orEmpty()) }.joinToString() }
        return Snapshot(records, bytes, Revision(start.revision, migrationDigest(ids.joinToString())), start.partialHistory)
    }

    private suspend fun checkRevision(revision: Revision) {
        require(storage.revision().revision == revision.generation) { "Wallet changed. Review the wallet again." }
    }

    private fun StoredCredential.migrationSize(): Int =
        (originalValue() ?: credential.credentialData.toString()).encodeToByteArray().size

    private fun MigrationItem.forReview(token: String) = copy(id = "$token/$id")

    private fun selectedIds(token: String, ids: Set<String>): Set<String> = ids.mapTo(mutableSetOf()) { id ->
        require(id.startsWith("$token/")) { "Choose items from the current review" }
        id.substring(token.length + 1)
    }

    private companion object {
        const val maxCredentials = 512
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
