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

    override suspend fun save(record: AuthorizationCodeRecord) {
        val key = issuerScope() to AuthorizationGrant.idFor(record.code)
        synchronized(lock) {
            val now = storeClock.now()
            if (now >= nextCleanup) {
                records.entries.removeAll { it.value.retainUntil <= now }
                nextCleanup = now + 1.minutes
            }
            if (records[key]?.let { it.retainUntil > now } == true) throw DuplicateCodeException()
            records[key] = AuthorizationGrant(record)
        }
    }

    override suspend fun get(id: String): AuthorizationGrant? {
        val key = issuerScope() to id
        return synchronized(lock) { records[key] }
    }

    override suspend fun updateIfCurrent(id: String, expected: AuthorizationGrant, replacement: AuthorizationGrant): Boolean {
        val key = issuerScope() to id
        return synchronized(lock) {
            if (records[key] != expected || expected.retainUntil <= storeClock.now()) return@synchronized false
            records[key] = replacement
            true
        }
    }
}
