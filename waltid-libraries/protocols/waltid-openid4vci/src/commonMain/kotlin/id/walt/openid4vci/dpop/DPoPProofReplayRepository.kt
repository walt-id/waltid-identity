package id.walt.openid4vci.dpop

import kotlin.time.Instant

/** Storage for one issuer's DPoP proof identifiers. Replicas must share the same store. */
fun interface DPoPProofReplayRepository {
    /**
     * Atomically claim [proofId], a digest of the verified key thumbprint and jti, until [expiresAt]
     * (an exclusive, whole-second storage deadline that includes the clock margin).
     * Return false only if a live claim already exists.
     * Throw if storage is unavailable.
     */
    suspend fun recordIfUnused(proofId: String, now: Instant, expiresAt: Instant): Boolean
}

internal open class DPoPReplayStoreUnavailableException(
    message: String = "DPoP proof replay store is unavailable",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
