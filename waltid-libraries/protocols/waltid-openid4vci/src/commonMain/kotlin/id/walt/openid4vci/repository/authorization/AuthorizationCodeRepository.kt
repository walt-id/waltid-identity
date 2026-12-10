package id.walt.openid4vci.repository.authorization

import kotlin.time.Instant
import kotlin.coroutines.cancellation.CancellationException

/**
 * Storage abstraction for authorization code sessions.
 */
interface AuthorizationCodeRepository {
    @Throws(DuplicateCodeException::class, CancellationException::class)
    suspend fun save(record: AuthorizationCodeRecord)

    /** Claim a pending code. Observing an already-used code does not change the grant. */
    suspend fun consume(
        id: String,
        binding: AuthorizationGrantBinding,
        isWithinLifetime: suspend (AuthorizationCodeRecord) -> Boolean = { true },
    ): AuthorizationCodeConsumption

    /** Revoke a claimed or active grant only if the repeat matches the original exchange. */
    suspend fun revokeIfBindingsMatch(id: String, binding: AuthorizationGrantBinding)

    /** Consume a pending code on a malformed first attempt and return its original record. */
    suspend fun invalidatePendingCode(id: String): AuthorizationCodeRecord?

    /** Activate only a live claim and retain its state through the last issued token expiry. */
    suspend fun activate(id: String, retainUntil: Instant): Boolean

    /** Check revocation and atomically extend retention when refresh issues a longer-lived access token. */
    suspend fun isActive(id: String, retainThrough: Instant? = null): Boolean
}

sealed interface AuthorizationCodeConsumption {
    data class Claimed(val record: AuthorizationCodeRecord) : AuthorizationCodeConsumption
    data object AlreadyUsed : AuthorizationCodeConsumption
    data object Invalid : AuthorizationCodeConsumption
}

class DuplicateCodeException : IllegalStateException("Code collision detected")
