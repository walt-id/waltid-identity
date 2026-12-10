package id.walt.openid4vci.repository.authorization

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

open class InMemoryAuthorizationCodeRepository(
    private val issuerScope: suspend () -> String = { "" },
    private val storeClock: Clock = Clock.System,
) : AuthorizationGrantRepository(storeClock) {
    private val records = mutableMapOf<Pair<String, String>, AuthorizationGrant>()
    private var nextCleanup = Instant.DISTANT_PAST
    private val lock = SynchronizedObject()

    override suspend fun read(id: String): AuthorizationGrant? {
        val key = issuerScope() to id
        return synchronized(lock) { records[key] }
    }

    override suspend fun replace(id: String, expected: AuthorizationGrant?, replacement: AuthorizationGrant): Boolean {
        val key = issuerScope() to id
        return synchronized(lock) {
            if (expected == null) {
                val now = storeClock.now()
                if (now >= nextCleanup) {
                    records.entries.removeAll { it.value.retainUntil <= now }
                    nextCleanup = now + 1.minutes
                }
                records[key]?.takeIf { it.retainUntil <= now }?.let { records.remove(key) }
            }
            if (records[key] != expected) return@synchronized false
            records[key] = replacement
            true
        }
    }
}
