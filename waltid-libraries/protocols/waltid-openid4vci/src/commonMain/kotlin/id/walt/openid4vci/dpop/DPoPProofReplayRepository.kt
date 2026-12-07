package id.walt.openid4vci.dpop

import kotlin.time.Instant

/** Stores DPoP replay keys for one issuer. Replicas must share the same store. */
fun interface DPoPProofReplayRepository {
    /**
     * Atomically record [replayKey], derived from the verified DPoP key thumbprint and the proof's `jti`.
     * Keep the record until [retainUntil], an exclusive, whole-second deadline that includes the clock margin.
     * Return false only if a live claim already exists.
     * Throw if storage is unavailable.
     */
    suspend fun recordIfUnused(replayKey: String, now: Instant, retainUntil: Instant): Boolean
}

internal class DPoPProofReplayRepositoryUnavailableException(
    message: String = "DPoP proof replay store is unavailable",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
