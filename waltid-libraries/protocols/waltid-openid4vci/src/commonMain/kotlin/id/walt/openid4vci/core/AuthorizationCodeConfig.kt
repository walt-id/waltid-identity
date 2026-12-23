package id.walt.openid4vci.core

import id.walt.openid4vci.repository.authorization.AuthorizationCodeRecord
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Resolves the lifetime in the current issuer's request context. */
class AuthorizationCodeConfig(
    internal val clock: Clock = Clock.System,
    private val lifetimeSeconds: suspend () -> Long = { DEFAULT_LIFETIME_SECONDS },
) {
    internal suspend fun lifetime(): Duration {
        val seconds = lifetimeSeconds()
        requireValidLifetime(seconds)
        return seconds.seconds
    }

    internal suspend fun claimDeadline(record: AuthorizationCodeRecord): Instant? {
        val issuedAt = record.issuedAt ?: return null
        val deadline = minOf(record.expiresAt, issuedAt + lifetime())
        val now = clock.now()
        return deadline.takeIf { issuedAt <= now && now < it }
    }

    companion object {
        const val DEFAULT_LIFETIME_SECONDS = 300L
        const val MAX_LIFETIME_SECONDS = 600L

        fun requireValidLifetime(seconds: Long) {
            require(seconds in 1..MAX_LIFETIME_SECONDS) {
                "authorizationCodeLifetimeSeconds must be between 1 and $MAX_LIFETIME_SECONDS"
            }
        }
    }
}
