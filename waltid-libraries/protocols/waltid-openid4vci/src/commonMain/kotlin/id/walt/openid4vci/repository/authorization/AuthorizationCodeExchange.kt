package id.walt.openid4vci.repository.authorization

import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

internal sealed interface AuthorizationCodeConsumption {
    data class Claimed(val record: AuthorizationCodeRecord) : AuthorizationCodeConsumption
    data object AlreadyUsed : AuthorizationCodeConsumption
    data object Invalid : AuthorizationCodeConsumption
}

internal class AuthorizationCodeExchange(
    private val repository: AuthorizationCodeRepository,
    private val clock: Clock,
) {
    suspend fun consume(
        id: String,
        binding: AuthorizationGrantBinding,
        isWithinLifetime: suspend (AuthorizationCodeRecord) -> Boolean = { true },
    ): AuthorizationCodeConsumption {
        while (true) {
            val current = repository.get(id) ?: return AuthorizationCodeConsumption.Invalid
            if (current.retainUntil <= clock.now()) return AuthorizationCodeConsumption.Invalid
            when (current.state) {
                AuthorizationGrantState.CLAIMED, AuthorizationGrantState.ACTIVE -> return AuthorizationCodeConsumption.AlreadyUsed
                AuthorizationGrantState.REVOKED -> return AuthorizationCodeConsumption.Invalid
                AuthorizationGrantState.PENDING -> {
                    val withinLifetime = isWithinLifetime(current.record)
                    val now = clock.now()
                    if (current.retainUntil <= now) return AuthorizationCodeConsumption.Invalid
                    val next = if (withinLifetime) {
                        current.copy(
                            record = current.record.spent(id),
                            state = AuthorizationGrantState.CLAIMED,
                            binding = binding,
                            retainUntil = now + 5.minutes,
                            revision = current.revision + 1,
                        )
                    } else current.invalidatePending(id)
                    if (repository.updateIfCurrent(id, current, next)) {
                        return if (withinLifetime) AuthorizationCodeConsumption.Claimed(current.record)
                        else AuthorizationCodeConsumption.Invalid
                    }
                }
            }
        }
    }

    suspend fun invalidatePendingCode(id: String): AuthorizationCodeRecord? {
        while (true) {
            val current = repository.get(id) ?: return null
            if (current.state != AuthorizationGrantState.PENDING || current.retainUntil <= clock.now()) return null
            if (repository.updateIfCurrent(id, current, current.invalidatePending(id))) return current.record
        }
    }

    suspend fun revokeIfBindingsMatch(id: String, binding: AuthorizationGrantBinding) {
        while (true) {
            val current = repository.get(id) ?: return
            when (current.state) {
                AuthorizationGrantState.PENDING, AuthorizationGrantState.REVOKED -> return
                AuthorizationGrantState.CLAIMED, AuthorizationGrantState.ACTIVE -> {
                    if (current.retainUntil <= clock.now() || current.binding?.matches(binding) != true) return
                    val revoked = current.copy(state = AuthorizationGrantState.REVOKED, revision = current.revision + 1)
                    if (repository.updateIfCurrent(id, current, revoked)) return
                }
            }
        }
    }

    private fun AuthorizationGrant.invalidatePending(id: String) = copy(
        record = record.spent(id),
        state = AuthorizationGrantState.REVOKED,
        revision = revision + 1,
    )

    private fun AuthorizationCodeRecord.spent(id: String) = toDefaultRecord().copy(code = id, pkceBinding = null)

    suspend fun activate(id: String, retainUntil: Instant): Boolean {
        val current = repository.get(id) ?: return false
        if (current.state != AuthorizationGrantState.CLAIMED || current.retainUntil <= clock.now()) return false
        return repository.updateIfCurrent(id, current, current.copy(state = AuthorizationGrantState.ACTIVE, retainUntil = retainUntil, revision = current.revision + 1))
    }

    /** At refresh, extend retention only if the new access token would outlive the grant. */
    suspend fun isActive(id: String, retainThrough: Instant? = null): Boolean {
        while (true) {
            val current = repository.get(id) ?: return false
            if (current.state != AuthorizationGrantState.ACTIVE || current.retainUntil <= clock.now()) return false
            if (retainThrough == null || retainThrough <= current.retainUntil) return true
            if (repository.updateIfCurrent(id, current, current.copy(retainUntil = retainThrough, revision = current.revision + 1))) return true
        }
    }
}
