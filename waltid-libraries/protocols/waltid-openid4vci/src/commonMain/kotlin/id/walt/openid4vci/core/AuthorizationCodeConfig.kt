package id.walt.openid4vci.core

import id.walt.openid4vci.repository.authorization.AuthorizationCodeRecord
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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

    internal suspend fun isWithinLifetime(record: AuthorizationCodeRecord): Boolean {
        val issuedAt = record.issuedAt ?: return false
        val deadline = minOf(record.expiresAt, issuedAt + lifetime())
        val now = clock.now()
        return issuedAt <= now && now < deadline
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
