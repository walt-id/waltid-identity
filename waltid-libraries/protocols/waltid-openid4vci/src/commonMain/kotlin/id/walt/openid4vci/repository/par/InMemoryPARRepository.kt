package id.walt.openid4vci.repository.par

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

/**
 * In-memory pushed authorization request repository.
 *
 * Suitable for single-instance deployments, development, and testing.
 */
class InMemoryPARRepository : PARRepository {
    private data class Entry(val record: PARRecord, val retainUntil: Instant)

    private val records = mutableMapOf<String, Entry>()
    private val mutex = Mutex()

    override suspend fun save(record: PARRecord): Unit = mutex.withLock {
        records.entries.removeAll { it.value.retainUntil <= record.createdAt }
        if (records.containsKey(record.requestId)) {
            throw DuplicatePARRecordException()
        }
        records[record.requestId] = Entry(record, record.expiresAt)
    }

    override suspend fun find(requestId: String, now: Instant): PARRecord? = mutex.withLock {
        records[requestId]?.record?.takeIf { it.isValid(now) }
    }

    override suspend fun retainForLogin(requestId: String, now: Instant, until: Instant): Boolean = mutex.withLock {
        val entry = records[requestId] ?: return@withLock false
        if (!entry.record.isValid(now)) return@withLock false
        records[requestId] = entry.copy(retainUntil = maxOf(entry.retainUntil, until))
        true
    }

    override suspend fun consume(requestId: String, now: Instant): PARRecord? = mutex.withLock {
        records.remove(requestId)?.takeIf { now < it.retainUntil }?.record
    }
}
