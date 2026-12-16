package id.walt.wallet2.mobile.swiftinterop

import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.migration.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
private data class ReviewSummary(val token: String, val items: List<MigrationItem>, val historyCount: Int)
@Serializable
private data class RestoreSummary(val id: String, val items: List<MigrationItemResult>, val history: MigrationHistoryResult?)

private fun MigrationRestore.summary() = RestoreSummary(id, items, history)

/** Wallet-scoped Swift bridge for local files and opaque review tokens. */
public class WalletBridgeMigration internal constructor(private val wallet: Wallet) {
    private val mutex = Mutex()
    private var exporting: MigrationExportReview? = null
    private var importing: MigrationImportReview? = null

    /** Reviews the local inventory. */
    public suspend fun reviewExport(): WalletBridgeResult<String> = walletBridgeCall { mutex.withLock {
        val review = wallet.reviewMigrationExport()
        exporting = review
        migrationJson.encodeToString(ReviewSummary(review.token, review.items, review.historyCount))
    } }

    /** Encrypts into a host-owned staging file. */
    public suspend fun write(token: String, ids: List<String>, includeHistory: Boolean, passphrase: String, path: String): WalletBridgeResult<Unit> =
        walletBridgeCall { mutex.withLock {
            val review = requireNotNull(exporting?.takeIf { it.token == token }) { "Review the export again" }
            withContext(Dispatchers.Default) {
                val chars = passphrase.toCharArray()
                try {
                    SystemFileSystem.sink(Path(path)).buffered().use { review.export(ids.toSet(), chars, it, includeHistory) }
                } finally { chars.fill(0.toChar()) }
            }
        } }

    /** Encrypts the transaction log alone into a host-owned staging file. */
    public suspend fun writeHistory(passphrase: String, path: String): WalletBridgeResult<Unit> = walletBridgeCall {
        withContext(Dispatchers.Default) {
            val chars = passphrase.toCharArray()
            try {
                SystemFileSystem.sink(Path(path)).buffered().use { wallet.exportTransactionLog(chars, it) }
            } finally { chars.fill(0.toChar()) }
        }
    }

    /** Opens the local source, authenticates it and retains one private snapshot. */
    public suspend fun preview(path: String, passphrase: String): WalletBridgeResult<String> = walletBridgeCall { mutex.withLock {
        val review = withContext(Dispatchers.Default) {
            val chars = passphrase.toCharArray()
            try {
                SystemFileSystem.source(Path(path)).buffered().use { wallet.previewMigrationImport(it, chars) }
            } finally { chars.fill(0.toChar()) }
        }
        importing = review
        migrationJson.encodeToString(ReviewSummary(review.token, review.items, review.historyCount))
    } }

    /** Discards a dismissed review. */
    public suspend fun discard(token: String): WalletBridgeResult<Unit> = walletBridgeCall { mutex.withLock {
        if (importing?.token == token) {
            importing?.discard()
            importing = null
        }
    } }

    /** Commits the holder's local selections. */
    public suspend fun apply(token: String, ids: List<String>, history: Boolean): WalletBridgeResult<String> = walletBridgeCall { mutex.withLock {
        val review = requireNotNull(importing?.takeIf { it.token == token }) { "Open and review the file again" }
        val restore = review.restore(ids.toSet(), history)
        importing = null
        migrationJson.encodeToString(restore.summary())
    } }

    /** Reads durable unfinished restores. */
    public suspend fun pending(): WalletBridgeResult<String> = walletBridgeCall {
        migrationJson.encodeToString(wallet.pendingMigrationRestores().map { it.summary() })
    }

    /** Resolves the next step with the shared PID-first policy. */
    public suspend fun next(id: String): WalletBridgeResult<String> = walletBridgeCall {
        val step = wallet.nextMigrationReissuance(id)
        buildJsonObject {
            when (step) {
                is MigrationReissuanceStep.VisitIssuer -> putJsonObject("visit") { put("item", migrationJson.encodeToJsonElement(step.item)) }
                is MigrationReissuanceStep.ReviewOffer -> putJsonObject("review") { put("session", step.session.id.value) }
                is MigrationReissuanceStep.ResumeDeferred -> putJsonObject("deferred") { put("continuation", step.continuationId.value) }
                is MigrationReissuanceStep.AwaitingIssuance -> putJsonObject("awaiting") { put("session", step.sessionId.value) }
                is MigrationReissuanceStep.Unavailable -> putJsonObject("unavailable") {
                    put("item", migrationJson.encodeToJsonElement(step.item))
                    put("canPostpone", step.canPostpone)
                }
                MigrationReissuanceStep.Complete -> putJsonObject("complete") {}
            }
        }.toString()
    }

    /** Records the holder's decision to continue without the unavailable PID. */
    public suspend fun postpone(restoreId: String, itemId: String): WalletBridgeResult<Unit> =
        walletBridgeCall { wallet.postponeMigrationItem(restoreId, itemId) }

    /** Records which destination item a browser visit may fulfil. */
    public suspend fun beginVisit(restoreId: String, itemId: String): WalletBridgeResult<String> =
        walletBridgeCall { wallet.beginMigrationIssuerVisit(restoreId, itemId) }

    /** Binds the issuer-returned offer and retains its normal issuance session. */
    public suspend fun submitOffer(restoreId: String, itemId: String, request: IssuanceRequest): WalletBridgeResult<String> =
        walletBridgeCall { wallet.submitMigrationOffer(restoreId, itemId, request).id.value }
}
