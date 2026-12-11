package id.walt.wallet2.status

import id.walt.credentials.status.CredentialStatus
import id.walt.credentials.status.StatusMeaning
import id.walt.credentials.status.entries
import id.walt.credentials.status.hasCheckError
import id.walt.credentials.status.lastObservation
import id.walt.credentials.status.matches
import id.walt.credentials.status.meaning
import id.walt.wallet2.data.StoredCredential
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * One protected notice and its acknowledgement alongside current evidence.
 *
 * @constructor Use a new [version] for a new adverse transition. Only revoked, invalid and suspended are
 * permitted.
 */
@Serializable
data class CredentialStatusNoticeState(
    /** Opaque notice identity. Return this exact version when the holder dismisses the warning. */
    val version: String,
    /** Opaque identity of the status reference within this credential. */
    val referenceId: String,
    /** The adverse meaning that prompted the warning. */
    val kind: StatusMeaning,
    /** Time the warning was first recorded for this notice version. */
    val checkedAt: Instant,
    /** True once this version has been dismissed. Keep that decision while the same warning persists. */
    val acknowledged: Boolean = false,
    /**
     * Revision immediately before the notice first became retainable. It protects acknowledgement across that
     * transition.
     */
    val previousEvidenceRevision: String? = null,
) {
    init { require(kind in adverseNoticeKinds) }
}

/**
 * A change to display after unlock. Acknowledge the exact version the holder saw.
 *
 * @constructor Pair the affected record with the warning, source time and current historical flag.
 */
@Serializable
data class PendingCredentialStatusNotice(
    /** Identifies one wallet-local record and its configured store. */
    val reference: WalletCredentialReference,
    /** Opaque notice identity. Return this exact version when the holder dismisses the warning. */
    val version: String,
    /** The adverse meaning that prompted the warning. */
    val kind: StatusMeaning,
    /** Time the warning was first recorded for this notice version. */
    val checkedAt: Instant,
    /** True when no matching observation still confirms this warning as fresh. */
    val historical: Boolean,
)

/** Atomic evidence and notice write result. */
enum class CredentialStatusCommit {
    /** A precondition changed. Neither evidence nor notice was written. */
    LOST,
    /** Both changes committed without introducing an unacknowledged notice version. */
    COMMITTED,
    /** Both changes committed with a new unacknowledged notice. Recheck authorization before alerting. */
    NOTICE_CREATED,
}

/** Durable holder notices with consistent reads and conditional writes alongside status evidence. */
interface CredentialStatusNoticeStore : CredentialStatusSnapshotStore {
    /**
     * Read signed bytes, revision and notice consistently. Return null for absence,
     * [CredentialStatusInput.Unreadable] for damaged bytes and throw on storage failure.
     */
    suspend fun readStatusInput(id: String): CredentialStatusInput?

    /**
     * Atomically acknowledge only the current, unacknowledged [version] for [credentialId] under an active
     * authorization. Return true only on a change. Preserve newer notices and the evidence revision.
     */
    suspend fun acknowledgeStatusNotice(credentialId: String, version: String): Boolean

    /**
     * Apply the same atomic preconditions as [compareAndSetCredentialStatus]. Run [transition] against the
     * current notice, including any concurrent acknowledgement, inside that transaction. Store its result
     * (null clears the notice) together with [updated]. Report [CredentialStatusCommit.NOTICE_CREATED] only
     * after committing a new unacknowledged version. Roll back on error and propagate storage failures.
     */
    suspend fun compareAndSetCredentialStatusAndNotice(
        credential: StoredCredential,
        expected: CredentialStatusStoredRecord?,
        updated: CredentialStatusStoredRecord,
        transition: (CredentialStatusNoticeState?) -> CredentialStatusNoticeState?,
    ): CredentialStatusCommit
}

internal val adverseNoticeKinds = listOf(StatusMeaning.REVOKED, StatusMeaning.INVALID, StatusMeaning.SUSPENDED)

internal fun CredentialStatus.noticeTransition(
    previous: CredentialStatusNoticeState?,
    authenticated: CredentialStatus,
    at: Instant,
    transferred: CredentialStatusNoticeState? = null,
): CredentialStatusNoticeState? {
    val preceding = listOfNotNull(transferred, previous)
    val evidence = entries
    val primary = adverseNoticeKinds.firstNotNullOfOrNull { kind ->
        val matching = evidence.filter { it.meaning == kind }
        matching.firstOrNull { it.lastObservation()?.isFresh(at) == true } ?: matching.firstOrNull()
    }
    val kind = primary?.meaning
    val observation = primary?.lastObservation()
    if (kind != null && observation != null &&
        authenticated.entries.any { it.matches(primary) && !it.hasCheckError && it.lastObservation() === observation } &&
        observation.checkedAt <= at && observation.validUntil?.let { at >= it } != true
    ) {
        return preceding.firstOrNull { it.kind == kind }?.copy(referenceId = primary.referenceId)
            ?: CredentialStatusNoticeState(Uuid.random().toString(), primary.referenceId, kind, observation.checkedAt)
    }
    // Unavailable evidence alone cannot introduce a warning or confirm recovery.
    return preceding.firstOrNull { notice -> evidence.any { it.referenceId == notice.referenceId && it.meaning == notice.kind } }
}
