package id.walt.openid4vci.repository.authorization

import kotlin.time.Instant
import kotlin.coroutines.cancellation.CancellationException

/**
 * Storage abstraction for authorization code sessions.
 */
interface AuthorizationCodeRepository {
    @Throws(DuplicateCodeException::class, CancellationException::class)
    suspend fun save(record: AuthorizationCodeRecord)

    /** Claim one pending code, or revoke a matching previous claim. A null binding invalidates only a pending code. */
    suspend fun redeem(
        id: String,
        binding: AuthorizationGrantBinding?,
        isWithinLifetime: suspend (AuthorizationCodeRecord) -> Boolean = { true },
    ): AuthorizationCodeRecord?

    /** Activate only a live claim and retain its state through the last issued token expiry. */
    suspend fun activate(id: String, retainUntil: Instant): Boolean

    /** Check revocation and atomically extend retention when refresh issues a longer-lived access token. */
    suspend fun isActive(id: String, retainThrough: Instant? = null): Boolean
}

class DuplicateCodeException : IllegalStateException("Code collision detected")
