package id.walt.wallet2.status

import id.walt.credentials.status.CredentialStatus
import id.walt.credentials.status.CredentialStatusPresentation
import id.walt.credentials.status.assess
import id.walt.wallet2.data.StoredCredential
import kotlinx.serialization.Serializable
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Instant

/**
 * A store-scoped credential identity. Custom stores can use overlapping IDs.
 *
 * @constructor Pair a nonnegative store index with its nonblank record ID.
 */
@Serializable
data class WalletCredentialReference(
    /** Zero-based position in the wallet's configured stores. Keep store order stable during review. */
    val storeIndex: Int,
    /** Nonblank ID assigned by that store. */
    val credentialId: String,
) {
    init { require(storeIndex >= 0 && credentialId.isNotBlank()) }
}

/**
 * A full stored credential with local evidence. Reading it performs no issuer check.
 *
 * @constructor Keep the record, store reference and evidence together at one evaluation time.
 */
data class WalletCredentialRead(
    /** Full stored record, including sensitive claims and any holder binding. */
    val credential: StoredCredential,
    /** Identifies one wallet-local record and its configured store. */
    val reference: WalletCredentialReference,
    /** Per-reference evidence, including discovery failure and any retained observations. */
    val status: CredentialStatus,
    /** Instant used to evaluate freshness across this result. */
    val evaluatedAt: Instant,
) {
    private val assessment = status.assess(evaluatedAt)
    /** Derived display meaning and review revision at [evaluatedAt]. */
    val presentation: CredentialStatusPresentation get() = assessment.presentation
}

/**
 * Local state at one instant. Refresh explicitly to contact issuers.
 *
 * @constructor Supply distinct records evaluated at the same instant. The snapshot copies the collections.
 */
class WalletCredentialStatusSnapshot(
    /** Instant used to evaluate freshness across this result. */
    val evaluatedAt: Instant,
    credentials: List<WalletCredentialStatus>,
    refreshing: Set<WalletCredentialReference>,
    /** Earliest useful due check, or null if none is known. The host owns scheduling. */
    val nextRefreshAt: Instant?,
    pendingNotices: List<PendingCredentialStatusNotice>,
) {
    /** Builds a snapshot with no pending notices. All records must use [evaluatedAt][WalletCredentialStatusSnapshot.evaluatedAt] and distinct references. */
    constructor(
        evaluatedAt: Instant,
        credentials: List<WalletCredentialStatus>,
        refreshing: Set<WalletCredentialReference> = emptySet(),
        nextRefreshAt: Instant? = null,
    ) : this(evaluatedAt, credentials, refreshing, nextRefreshAt, emptyList())

    private val values = credentials.toList()
    private val active = refreshing.toSet()
    private val notices = pendingNotices.toList()
    /** Changes to present after unlock, derived from the same signed credentials as the status entries. */
    val pendingNotices: List<PendingCredentialStatusNotice> get() = notices.toList()
    /** One local status per distinct store reference, in inventory order. */
    val credentials: List<WalletCredentialStatus> get() = values.toList()
    /** Records with an active check in this service when the snapshot was built. */
    val refreshing: Set<WalletCredentialReference> get() = active.toSet()
    init {
        require(values.all { it.evaluatedAt == evaluatedAt })
        require(values.map { it.reference }.distinct().size == values.size)
    }
    /** Compares evaluation time, ordered records, active checks, next refresh and pending notices. */
    override fun equals(other: Any?) = other is WalletCredentialStatusSnapshot && evaluatedAt == other.evaluatedAt &&
        values == other.values && active == other.active && nextRefreshAt == other.nextRefreshAt && notices == other.notices
    /** Includes the same dated state and notices as equality. */
    override fun hashCode() = listOf(evaluatedAt, values, active, nextRefreshAt, notices).hashCode()
}

/**
 * One local assessment without the full credential.
 *
 * @constructor Supply the source record, evidence and instant to use for freshness.
 */
data class WalletCredentialStatus(
    /** Identifies one wallet-local record and its configured store. */
    val reference: WalletCredentialReference,
    /** Per-reference evidence, including discovery failure and any retained observations. */
    val status: CredentialStatus,
    /** Instant used to evaluate freshness across this result. */
    val evaluatedAt: Instant,
) {
    private val assessment = status.assess(evaluatedAt)
    /** Derived display meaning and review revision at [evaluatedAt]. */
    val presentation: CredentialStatusPresentation get() = assessment.presentation
}

/** Controls admission to an explicit refresh. Neither mode bypasses validity or server limits. */
@Serializable
enum class CredentialStatusRefreshMode {
    /** Skip records with fresh observations or local retry delays. Check due references when eligible. */
    IF_DUE,
    /** Request revalidation even for fresh records. A concurrent check or batch fetch may be shared. */
    FORCE,
}

/** Disposition for one selected record. Match results by reference, independent of work order. */
@Serializable
enum class CredentialStatusRefreshOutcome {
    /** The attempt ended. Inspect discovery and individual checks for errors or retained evidence. */
    COMPLETED,
    /** No new check was needed or eligible. The record may lack a supported reference. */
    UNCHANGED,
    /** Work or commit could not finish within limits or against the current state. Reread and retry later. */
    DEFERRED,
    /** The selected record disappeared or changed during work. Reload the inventory before retrying. */
    REMOVED,
}

/**
 * Evidence returned by an explicit attempt. Reread the snapshot for current display and pending notices.
 *
 * @constructor Pair the selected record with its work outcome and resulting evidence.
 */
@Serializable
data class CredentialStatusRefreshResult(
    /** Identifies one wallet-local record and its configured store. */
    val reference: WalletCredentialReference,
    /** Work disposition. A completed attempt can still contain failed checks. */
    val outcome: CredentialStatusRefreshOutcome,
    /** Per-reference evidence, including discovery failure and any retained observations. */
    val status: CredentialStatus,
)

/**
 * Protected evidence for one credential. Exclude restricted references, signed lists and history.
 *
 * @constructor Bind only retainable [metadata] to its signed fingerprint and effective trust policy.
 */
@Serializable
data class PersistedCredentialStatus(
    /** Storage schema. The service restores version 2 when credential and references still match. */
    val schemaVersion: Int = 2,
    /** Digest of credential format and issuer-signed content. Changes invalidate stored evidence. */
    val credentialFingerprint: String,
    /**
     * Stable identifier for the resolver and trust configuration. A missing or changed ID prevents fresh reuse
     * on restore.
     */
    val trustPolicyId: String?,
    /** Only retainable status facts for this signed credential. Omitted references must be rediscovered. */
    val metadata: CredentialStatus,
)

/**
 * One durable revision. Preserve it on a clear so an earlier concurrent write cannot restore superseded
 * evidence.
 *
 * @constructor Use a new opaque [revision] for each successful write, even when [snapshot] is null.
 */
@Serializable
data class CredentialStatusStoredRecord(
    /** Opaque write identity. Never reuse it, even when returning to identical evidence. */
    val revision: String,
    /** Protected evidence, or null when cleared. Keep the enclosing revision in either case. */
    val snapshot: PersistedCredentialStatus?,
)

/**
 * Optional durability for a wallet-scoped credential store. Protect these records alongside credentials.
 * Remove evidence and notices with the corresponding credential and invalidate them on replacement. Surface
 * storage failures to callers.
 *
 * Use [CredentialStatusNoticeStore] for durable acknowledgements and [CredentialStatusInventory] for paging.
 */
interface CredentialStatusSnapshotStore {
    /** Read the exact current revision, including clears. Return null only when this ID has no stored revision. */
    suspend fun readCredentialStatusRecord(credentialId: String): CredentialStatusStoredRecord?

    /**
     * Read the optional payload. For conditional writes use [readCredentialStatusRecord] so a clear retains
     * its revision.
     */
    suspend fun readCredentialStatus(credentialId: String): PersistedCredentialStatus? =
        readCredentialStatusRecord(credentialId)?.snapshot

    /**
     * In one transaction verify the wallet and any maintenance grant are still authorized, the signed record
     * still matches [credential], and the stored revision and snapshot equal [expected]. A null expectation
     * means no revision. Store [updated] with a new revision even on clear. Return false without writing if a
     * precondition changed. Throw on storage failure.
     */
    suspend fun compareAndSetCredentialStatus(
        credential: StoredCredential,
        expected: CredentialStatusStoredRecord?,
        updated: CredentialStatusStoredRecord,
    ): Boolean
}

/** Metadata changes do not invalidate status; replacement of the signed credential does. */
fun StoredCredential.statusFingerprint(): String =
    SHA256().digest("${credential.format}|${credential.signed}".encodeToByteArray()).toHexString()
