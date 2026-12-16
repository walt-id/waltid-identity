package id.walt.openid4vci.repository.authorization

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

open class InMemoryAuthorizationCodeRepository(
    private val issuerScope: suspend () -> String = { "" },
    private val storeClock: Clock = Clock.System,
) : AuthorizationCodeRepository {
    private val records = mutableMapOf<Pair<String, String>, AuthorizationGrant>()
    private var nextCleanup = Instant.DISTANT_PAST
    private val lock = SynchronizedObject()

    override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
        require(grant.isNextRevisionOf(expected))
        val key = issuerScope() to grant.id
        return synchronized(lock) {
            val now = storeClock.now()
            if (expected == null) {
                if (now >= nextCleanup) {
                    records.entries.removeAll { it.value.retainUntil <= now }
                    nextCleanup = now + 1.minutes
                }
                if (records[key]?.let { it.retainUntil > now } == true) throw DuplicateCodeException()
            } else if (records[key] != expected ||
                (expected.retainUntil <= now && grant.state != AuthorizationGrantState.REVOKED)
            ) {
                return@synchronized false
            }
            records[key] = grant
            true
        }
    }

    override suspend fun get(id: String): AuthorizationGrant? {
        val key = issuerScope() to id
        return synchronized(lock) { records[key] }
    }
}
