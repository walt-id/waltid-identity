package id.walt.openid4vci.repository.par

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * In-memory pushed authorization request repository.
 *
 * Suitable for single-instance deployments, development, and testing.
 */
class InMemoryPARRepository(private val loginLifetime: Duration = Duration.ZERO) : PARRepository {
    private val records = mutableMapOf<String, PARRecord>()
    private val mutex = Mutex()

    init {
        require(loginLifetime.isFinite() && !loginLifetime.isNegative()) { "PAR login lifetime must be finite and non-negative" }
    }

    override suspend fun save(record: PARRecord): Unit = mutex.withLock {
        records.entries.removeAll { it.value.expiresAt + loginLifetime <= record.createdAt }
        if (records.containsKey(record.requestId)) {
            throw DuplicatePARRecordException()
        }
        records[record.requestId] = record
    }

    override suspend fun get(requestId: String, now: Instant): PARRecord? = mutex.withLock {
        records[requestId]?.takeIf { it.isValid(now) }
    }

    override suspend fun consume(requestId: String, now: Instant): PARRecord? = mutex.withLock {
        records.remove(requestId)?.takeIf { now < it.expiresAt + loginLifetime }
    }
}
