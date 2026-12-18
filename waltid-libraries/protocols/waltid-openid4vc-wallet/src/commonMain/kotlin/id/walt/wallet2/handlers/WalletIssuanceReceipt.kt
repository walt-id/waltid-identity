package id.walt.wallet2.handlers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.hours

/** Last recorded step. A local save may follow either an immediate response or a later collection. */
@Serializable
enum class IssuanceReceiptStage {
    /** Redeeming a grant. A missing reply can mean a single-use code was consumed. */
    TOKEN,
    /** Preparing a proof or requesting a credential. */
    CREDENTIAL,
    /** Collecting an earlier delivery from the issuer. */
    COLLECTION,
    /** Writing received credentials into this wallet. */
    STORAGE,
}

/** What the wallet can establish about the last step. Check stored IDs even on failure. */
@Serializable
enum class IssuanceReceiptStatus {
    /** Work may still be running or its effect is unknown. Reconcile before starting another exchange. */
    UNCONFIRMED,
    /** The step failed. Use the current session or delivery state to decide whether retry is available. */
    FAILED,
    /** The wallet retained a decision or delivery. Check which work is still pending. */
    PENDING,
    /** The wallet confirmed storage. The holder may since have deleted the credentials. */
    STORED,
}

/**
 * Last known result of grant redemption or of one separately resumed delivery. Retained for 24 hours
 * from its last update. This is a historical observation. Only a live continuation can authorize more work.
 */
@Serializable
data class WalletIssuanceReceipt internal constructor(
    /** Local ID of the resumed delivery. Null for the original grant and its immediate deliveries. */
    val deliveryId: String?,
    /** Last step reached by this operation. */
    val stage: IssuanceReceiptStage,
    /** Last observed outcome. Never infer that an unconfirmed request can safely be sent again. */
    val status: IssuanceReceiptStatus,
    /** IDs confirmed stored by this operation, including earlier successes in a partial batch. */
    val storedCredentialIds: List<String>,
    /** Local delivery IDs known at this step. Match against the current list before offering to resume. */
    val pendingDeliveryIds: List<String>,
) {
    /** Omits the private wallet and delivery identifiers. */
    override fun toString(): String = "WalletIssuanceReceipt(stage=$stage, status=$status)"
}

internal val receiptLifetime = 24.hours

internal fun resultRecordId(sessionId: String, deliveryId: String?) = "result:$sessionId:${deliveryId.orEmpty()}"

// Only this local write can supply a missing acknowledgement. Other pending deliveries
// may already belong to a separately resumed operation.
@Serializable
internal data class StoredIssuanceResult(val receipt: WalletIssuanceReceipt, val writing: String? = null)

// A single active session or claimed delivery owns each row. Independent deliveries never overwrite
// one another. Only local IDs and the last step survive. Write before effects and before releasing ownership.
internal class IssuanceProgress(
    private val runtime: WalletIssuanceSessionState,
    private val sessionId: String,
    private val deliveryId: String?,
    private val now: () -> Long,
    stored: List<String> = emptyList(),
    pending: List<String> = emptyList(),
) {
    private val saved = stored.toMutableSet()
    private val deliveries = pending.toMutableSet()
    private var writing: String? = null
    private var stage = IssuanceReceiptStage.TOKEN
    private var awaitingReply = false

    suspend fun begin(step: IssuanceReceiptStage) {
        stage = step
        write(IssuanceReceiptStatus.UNCONFIRMED)
        awaitingReply = step != IssuanceReceiptStage.STORAGE
    }

    suspend fun preparingCredential() {
        answered()
        stage = IssuanceReceiptStage.CREDENTIAL
        write(IssuanceReceiptStatus.UNCONFIRMED)
    }

    fun answered() {
        awaitingReply = false
    }

    suspend fun saving(id: String, previouslyStored: List<String>) {
        deliveries += id
        writing = id
        saved += previouslyStored
        begin(IssuanceReceiptStage.STORAGE)
    }

    suspend fun stored(id: String) {
        saved += id
        write(IssuanceReceiptStatus.UNCONFIRMED)
    }

    suspend fun deferred(id: String) {
        deliveries += id
        write(IssuanceReceiptStatus.PENDING)
    }

    suspend fun savedDelivery(id: String) {
        deliveries -= id
        writing = null
        write(if (deliveryId == null) IssuanceReceiptStatus.UNCONFIRMED else IssuanceReceiptStatus.STORED)
    }

    fun reconcilePending(pending: List<WalletIssuanceContinuation>) {
        deliveries.clear()
        pending.mapTo(deliveries) { it.id }
    }

    suspend fun finish(result: IssuanceReceiptStatus) { write(result) }

    suspend fun failure(code: WalletIssuanceErrorCode): WalletIssuanceErrorCode {
        if (awaitingReply) return WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN
        if (stage == IssuanceReceiptStage.STORAGE && code == WalletIssuanceErrorCode.STORAGE) return code
        return try {
            write(IssuanceReceiptStatus.FAILED)
            code
        } catch (_: IssuanceStageException) {
            // Keep the last conservative observation if even recording the failure is impossible.
            WalletIssuanceErrorCode.STORAGE
        }
    }

    suspend fun beginCollection(claim: WalletIssuanceSessionRecord?): WalletIssuanceSessionRecord {
        stage = IssuanceReceiptStage.COLLECTION
        // The persisted claim advances even for two polls in the same clock tick.
        val receipt = write(IssuanceReceiptStatus.UNCONFIRMED, timestamp = claim?.updatedAtEpochMilliseconds ?: now())
        awaitingReply = true
        return receipt
    }

    suspend fun releaseCollection(expected: WalletIssuanceSessionRecord, result: IssuanceReceiptStatus) {
        write(result, expected)
    }

    private suspend fun write(
        result: IssuanceReceiptStatus,
        expected: WalletIssuanceSessionRecord? = null,
        timestamp: Long = now(),
    ): WalletIssuanceSessionRecord {
        val receipt = WalletIssuanceReceipt(deliveryId, stage, result, saved.toList(), deliveries.toList())
        val record = WalletIssuanceSessionRecord(resultRecordId(sessionId, deliveryId), sessionId,
            WalletIssuanceSessionRecordKind.RESULT, Json.encodeToString(StoredIssuanceResult(receipt, writing)), timestamp)
        val written = try {
            withContext(NonCancellable) {
                if (expected == null) {
                    requireNotNull(runtime.store).put(record)
                    true
                } else runtime.compareAndSet(expected, record)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw IssuanceStageException(WalletIssuanceErrorCode.STORAGE, error)
        }
        currentCoroutineContext().ensureActive()
        if (!written) throw IssuanceStageException(WalletIssuanceErrorCode.INVALID_SESSION)
        return record
    }
}
