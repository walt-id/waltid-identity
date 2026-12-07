package id.walt.openid4vci.dpop

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

internal class DPoPReplayCacheFullException : DPoPReplayStoreUnavailableException("DPoP proof replay cache is full")

/** Bounded replay storage for a single process. Live claims are never evicted to make room. */
class InMemoryDPoPProofReplayRepository(private val capacity: Int = 100_000) : DPoPProofReplayRepository {
    private val mutex = Mutex()
    private val retainUntilByKey = mutableMapOf<String, Instant>()
    private var lastPrunedSecond = Long.MIN_VALUE

    override suspend fun recordIfUnused(replayKey: String, now: Instant, retainUntil: Instant): Boolean = mutex.withLock {
        // Proof validity uses whole seconds. A sweep per second suffices even during a burst.
        if (now.epochSeconds > lastPrunedSecond) {
            retainUntilByKey.entries.removeAll { it.value <= now }
            lastPrunedSecond = now.epochSeconds
        }
        if (replayKey in retainUntilByKey) return@withLock false
        if (retainUntilByKey.size >= capacity) throw DPoPReplayCacheFullException()
        retainUntilByKey[replayKey] = retainUntil
        true
    }
}
