package id.walt.wallet2.mobile.migration

import id.walt.wallet2.history.markMigrationReissuance
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.issuance.IssuanceSessionId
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

/** Owns the one current review and the durable commit point for this open wallet. */
internal class WalletMigration(
    private val storage: MigrationStorage,
    private val credentials: WalletCredentialStore,
    profiles: List<MigrationCredentialProfile>,
    private val receiptTrust: id.walt.wallet2.issuance.CredentialReceiptTrust?,
) {
    val log get() = storage.log
    private val inventory = MigrationInventory(profiles.toList())
    private val mutex = Mutex()
    private var exporting: Pair<String, Revision>? = null
    private var importing: ImportSnapshot? = null

    private data class Revision(val generation: Long, val credentials: String)
    private data class Snapshot(val records: List<StoredCredential>, val history: List<JsonObject>,
                                val revision: Revision, val partialHistory: Boolean)
    private data class ImportSnapshot(val token: String, val documentId: String, val revision: Revision,
                                      val history: List<JsonObject>, val items: List<JournalItem>)

    suspend fun reviewExport(): MigrationExportReview = withContext(Dispatchers.Default) {
        mutex.withLock {
            val snapshot = snapshot()
            val token = Uuid.random().toString()
            val items = snapshot.records.map { inventory.describe(it).item }
            exporting = token to snapshot.revision
            MigrationExportReview(token, items, snapshot.history.size, snapshot.partialHistory)
        }
    }

    suspend fun export(review: MigrationExportReview, requested: Set<String>, password: CharArray, sink: Sink) {
        val ids = requested.toSet()
        val data = withContext(Dispatchers.Default) { mutex.withLock {
            val snapshot = snapshot()
            require(exporting == review.token to snapshot.revision) { "Wallet changed. Review the export again." }
            val entries = snapshot.records.map { inventory.describe(it) }
            require(ids.all { id -> entries.any { it.item.id == id && it.value != null } }) { "Review the selected credential values again" }
            MigrationData(snapshot.history, entries.filterNot { it.item.id in ids }.mapNotNull { it.reference },
                entries.filter { it.item.id in ids }.mapNotNull { it.value })
        } }
        val bytes = migrationJson.encodeToString(data).encodeToByteArray()
        try { MigrationDocument.write(bytes, password, sink) } finally { bytes.fill(0) }
    }

    suspend fun preview(source: Source, password: CharArray): MigrationImportReview = withContext(Dispatchers.Default) {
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
        val eventIds = mutableSetOf<String>()
        for (event in events) {
            require(eventIds.add(event.requiredString("transactionIdentifier")) && event.requiredString("time").isNotEmpty() &&
                event.requiredString("transactionType").isNotEmpty() && event.requiredString("transactionResult") in setOf("Completed", "NotCompleted")) {
                "Invalid or repeated transaction in migration history"
            }
        }
        val documentId = migrationDigest(migrationJson.encodeToString(document))
        val items = buildList {
            document.listOfCredentials.forEachIndexed { index, ref ->
                val profile = inventory.issuerFor(ref)
                val display = MigrationItem("reference-" + index, ref.credentialIdentifier,
                    profile?.issuerName ?: (ref.issuerName as? JsonPrimitive)?.contentOrNull,
                    if (profile != null) MigrationAction.RequestFromIssuer else MigrationAction.Unavailable)
                add(JournalItem(display, ref))
            }
            document.nonDeviceBoundCredentials.forEachIndexed { index, value ->
                val profile = inventory.prepare(value)?.profile
                val display = MigrationItem("value-" + index, profile?.credentialType ?: value.format,
                    profile?.issuerName, if (profile == null) MigrationAction.Unavailable else MigrationAction.RestoreFromFile)
                add(JournalItem(display, staged = value))
            }
        }
        mutex.withLock {
            val token = Uuid.random().toString()
            importing = ImportSnapshot(token, documentId, snapshot().revision, events, items)
            MigrationImportReview(token, items.map { it.display }, events.size, ::discard)
        }
    }

    private suspend fun discard(token: String) = mutex.withLock { if (importing?.token == token) importing = null }
    fun close() { importing = null; exporting = null; storage.close() }

    suspend fun apply(wallet: Wallet, review: MigrationImportReview, selection: MigrationImportSelection): MigrationRestore =
        withContext(Dispatchers.Default) { mutex.withLock {
            val reviewed = requireNotNull(importing?.takeIf { it.token == review.token }) { "Open and review the file again" }
            val selected = selection.itemIds.toSet()
            require(selected.all { id -> reviewed.items.any { it.display.id == id && it.display.action != MigrationAction.Unavailable } }) {
                "Choose available items from this review"
            }
            val before = snapshot()
            require(before.revision == reviewed.revision) { "Wallet changed. Review the import again." }
            val prepared = mutableMapOf<String, StoredCredential>()
            val seenIdentities = mutableMapOf<String, StoredCredential>()
            val writes = reviewed.items.filter { it.display.id in selected }.associateWith { item ->
                val value = item.staged
                if (value == null) return@associateWith "Pending"
                val verified = inventory.prepare(value) ?: error("Credential trust changed. Review the file again.")
                require(receiptTrust?.permitsRegistration(verified.stored) != false) { "Destination issuer trust changed" }
                val key = verified.stored.id
                val identity = verified.stored.migrationIdentity()
                val existing = before.records.firstOrNull {
                    it.id == key || it.originalValue() == value.credential || (identity != null && it.migrationIdentity() == identity)
                } ?: identity?.let(seenIdentities::get)
                if (identity != null) seenIdentities[identity] = verified.stored
                when {
                    existing != null -> if (existing.originalValue() == value.credential) "Skipped" else "Conflict"
                    key in prepared -> "Skipped"
                    else -> { prepared[key] = verified.stored.copy(addedAt = Clock.System.now()); "Staged" }
                }
            }
            currentCoroutineContext().ensureActive()
            val items = writes.map { (item, state) ->
                val target = item.staged?.let { "migration-" + migrationDigest(it.credential) }
                val row = MigrationItemRecord(reviewed.documentId + "/" + item.display.id, reviewed.documentId, item, state, target)
                SelectedMigrationItem(row, if (state == "Staged") prepared.getValue(requireNotNull(target)) else null)
            }
            storage.accept(before.revision.generation, reviewed.documentId, reviewed.history.takeIf { selection.restoreHistory }, items)
            importing = null
            finishStaged()
            receipt(wallet, reviewed.documentId, reviewed.items.filter { it.display.id !in selected }.map { it.display })
        } }

    /** The host credential store may have accepted a write just before process death. */
    suspend fun recover() = mutex.withLock {
        storage.recoverOverrideDeletions()
        storage.items().filter { it.state == "Pending" }.mapNotNull { it.sessionId }.distinct().forEach { log.markMigrationReissuance(it) }
        finishStaged()
    }

    private suspend fun finishStaged() {
        for (row in storage.items().filter { it.state == "Staged" }) {
            val item = row.item
            val value = requireNotNull(item.staged)
            val existing = credentials.getCredential(requireNotNull(row.credentialId))
            val state = when {
                existing != null -> if (existing.originalValue() == value.credential) "Restored" else "Conflict"
                else -> {
                    val record = inventory.prepare(value)
                    if (record == null || receiptTrust?.permitsRegistration(record.stored) == false) "Conflict" else {
                        credentials.addCredential(record.stored.copy(addedAt = Clock.System.now()))
                        "Restored"
                    }
                }
            }
            storage.finishStaged(row, state)
        }
    }

    suspend fun pending(wallet: Wallet): List<MigrationRestore> = mutex.withLock {
        finishStaged()
        reconcile()
        storage.items().filter { it.state == "Pending" }.map { it.documentId }.distinct().map { receipt(wallet, it) }
    }

    private suspend fun receipt(wallet: Wallet, documentId: String, omitted: List<MigrationItem> = emptyList()): MigrationRestore {
        val results = storage.items().filter { it.documentId == documentId }
            .map { MigrationItemResult(it.item.display, MigrationDisposition.valueOf(it.state)) }
        val recorded = results.mapTo(mutableSetOf()) { it.item.id }
        return MigrationRestore(documentId, results + omitted.filterNot { it.id in recorded }.map {
            MigrationItemResult(it, MigrationDisposition.Skipped)
        }, wallet::nextMigrationReissuance)
    }

    suspend fun next(wallet: Wallet, documentId: String): MigrationReissuanceStep = mutex.withLock {
        reconcile()
        val row = nextRow(documentId) ?: return@withLock MigrationReissuanceStep.Complete
        val item = row.item
        val session = row.sessionId
        if (session != null) {
            wallet.resumeIssuance(IssuanceSessionId(session))?.let { return@withLock MigrationReissuanceStep.ReviewOffer(it) }
            wallet.migrationContinuation(session)?.let { return@withLock MigrationReissuanceStep.ResumeDeferred(it) }
            return@withLock MigrationReissuanceStep.AwaitingIssuance(session)
        }
        val profile = inventory.issuerFor(requireNotNull(item.reference)) ?: return@withLock MigrationReissuanceStep.Unavailable(item.display)
        MigrationReissuanceStep.VisitIssuer(item.display, profile.supplyPointURL)
    }

    suspend fun beginVisit(documentId: String, itemId: String): String = mutex.withLock {
        val row = requireNotNull(nextRow(documentId)) { "The request has already completed" }
        require(row.sessionId == null && row.item.display.id == itemId) { "Resume the current issuer request" }
        val profile = requireNotNull(row.item.reference?.let(inventory::issuerFor)) { "Issuer registration is unavailable" }
        storage.beginVisit(row.id)
        profile.supplyPointURL
    }

    /** An ordinary incoming offer can complete a browser visit after process death. */
    suspend fun correlateVisit(session: IssuanceSession) = mutex.withLock {
        val row = storage.visitingItem() ?: return@withLock
        if (row.state == "Pending" && row.sessionId == null && matches(session, row.item)) {
            storage.link(row, session.id.value, fromVisit = true)
            log.markMigrationReissuance(session.id.value)
        }
    }

    suspend fun releaseUnaccepted(session: String) = storage.releaseUnaccepted(session)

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
            log.markMigrationReissuance(session.id.value)
            session
        } catch (failure: Throwable) {
            withContext(kotlinx.coroutines.NonCancellable) { wallet.cancelIssuance(session.id) }
            throw failure
        }
    }

    private suspend fun nextRow(documentId: String): MigrationItemRecord? = storage.items()
        .filter { it.documentId == documentId && it.state == "Pending" }
        .minByOrNull { if (it.item.reference?.issuerType == "PIDProvider") 0 else 1 }

    private suspend fun reconcile() {
        val active = storage.items().filter { it.state == "Pending" && it.sessionId != null }
            .associateBy { it.sessionId }
        if (active.isEmpty()) return
        credentials.listCredentials().collect { record ->
            val session = (record.metadata?.get("walt.id:issuance-session") as? JsonPrimitive)?.content ?: return@collect
            val row = active[session] ?: return@collect
            val ref = row.item.reference ?: return@collect
            val verified = inventory.describe(record)
            if (verified.reference == ref || verified.reference?.let { inventory.issuerFor(it) == inventory.issuerFor(ref) } == true)
                storage.finishIssuance(record.id, session)
        }
    }

    suspend fun verifyIssuance(sessionId: String, record: StoredCredential) {
        val row = storage.itemForSession(sessionId) ?: return
        val ref = requireNotNull(row.item.reference)
        val actual = inventory.describe(record).reference
        require(actual != null && inventory.issuerFor(actual) == inventory.issuerFor(ref)) { "The credential does not match the selected issuer request" }
    }

    suspend fun deleteCredential(id: String): Boolean = mutex.withLock {
        val record = credentials.getCredential(id) ?: return@withLock false
        val ref = inventory.describe(record).reference
        val event = buildJsonObject {
            put("transactionIdentifier", Uuid.random().toString())
            put("time", Clock.System.now().toString())
            put("transactionType", "CredentialDeletion")
            put("transactionResult", "Completed")
            if (ref != null) putJsonObject("credentialDeletion") {
                put("credentialIdentifier", ref.credentialIdentifier)
                put("credentialIssuerIdentifier", ref.issuerIdentifier)
                put("credentialIssuerName", ref.issuerName)
            }
        }
        storage.deleteWithHistory(record, event)
    }

    suspend fun historyPage(afterId: String?, limit: Int): List<JsonObject> {
        require(limit in 1..512)
        return storage.historyPage(afterId, limit)
    }

    suspend fun history(): List<JsonObject> = buildList {
        var cursor: String? = null
        var bytes = 0L
        do {
            val page = historyPage(cursor, 64)
            for (event in page) {
                bytes += event.toString().encodeToByteArray().size
                require(size < maxEvents && bytes <= MigrationDocument.maxPlaintext) { "Wallet history exceeds the migration file limit" }
                add(event)
                cursor = event.requiredString("transactionIdentifier")
            }
        } while (page.size == 64)
    }

    suspend fun exportHistory(password: CharArray, destination: Sink) = withContext(Dispatchers.Default) {
        val bytes = mutex.withLock {
            val start = storage.revision()
            val entries = history()
            require(storage.revision() == start) { "Wallet history changed. Start the export again." }
            JsonArray(entries).toString().encodeToByteArray()
        }
        try { MigrationDocument.write(bytes, password, destination) } finally { bytes.fill(0) }
    }

    suspend fun purgeHistory() = storage.purgeHistory()

    private suspend fun snapshot(): Snapshot {
        val start = storage.revision()
        storage.checkCredentialBudget(maxCredentials, MigrationDocument.maxPlaintext)
        val records = mutableListOf<StoredCredential>()
        var bytes = 0L
        credentials.listCredentials().collect { entry ->
            bytes += entry.originalValue()?.length ?: entry.credential.credentialData.toString().length
            require(records.size < maxCredentials && bytes <= MigrationDocument.maxPlaintext) { "Wallet inventory exceeds the migration file limit" }
            records += entry
        }
        val history = history()
        require(storage.revision() == start) { "Wallet changed. Review the wallet again." }
        val ids = records.sortedBy { it.id }.map { record -> listOf(record.id, record.originalValue(),
            record.holderKeyBinding?.toString(), record.metadata?.toString(), record.credential.credentialData.toString()).map { migrationDigest(it.orEmpty()) }.joinToString() }
        return Snapshot(records, history, Revision(start.revision, migrationDigest(ids.joinToString())), start.partialHistory)
    }


    private companion object {
        const val maxCredentials = 512
        const val maxEvents = 8192
    }
}

private fun JsonObject.requiredString(key: String): String =
    requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content) { "Incomplete migration history" }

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
