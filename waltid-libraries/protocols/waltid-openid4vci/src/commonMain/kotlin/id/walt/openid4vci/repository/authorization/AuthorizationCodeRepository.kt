package id.walt.openid4vci.repository.authorization

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/** Storage for grants belonging to one authorization server. */
interface AuthorizationCodeRepository {
    /**
     * Insert a new grant, throwing [DuplicateCodeException] on collision. With [expected], atomically
     * replace that snapshot and its expiry. Reject a changed snapshot. Once its storage deadline
     * passes, a retained snapshot may still transition to REVOKED so clock skew cannot undo a replay.
     * Reject every other transition after that deadline.
     * Each replacement carries the next revision of the same grant. A spent code stays inactive,
     * and a revoked grant stays revoked even when the caller holds its latest revision.
     */
    @Throws(DuplicateCodeException::class, CancellationException::class)
    suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant? = null): Boolean

    /** Read a snapshot by grant ID, including spent codes retained for replay detection. */
    suspend fun get(id: String): AuthorizationGrant?

    /** Spend a pending code once. A binding claims it for signing. A null binding discards it. */
    suspend fun consume(pending: AuthorizationGrant, binding: AuthorizationGrantBinding?, retainUntil: Instant): Boolean {
        if (!pending.codeActive) return false
        val spent = pending.copy(
            record = pending.record.toDefaultRecord().copy(code = pending.id, pkceBinding = null),
            state = if (binding == null) AuthorizationGrantState.REVOKED else AuthorizationGrantState.CLAIMED,
            binding = binding,
            retainUntil = retainUntil,
            revision = pending.revision + 1,
        )
        return save(spent, pending)
    }
}

class DuplicateCodeException : IllegalStateException("Code collision detected")
