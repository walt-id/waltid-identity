package id.walt.openid4vci.repository.replay

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

/** Bounded replay storage for a single process. Live claims are never evicted to make room. */
class InMemoryProofReplayRepository(private val capacity: Int = 100_000) : ProofReplayRepository {
    private val mutex = Mutex()
    private val retainUntilByKey = mutableMapOf<String, Instant>()
    private var lastPrunedSecond = Long.MIN_VALUE

    override suspend fun recordIfUnused(
        namespace: ProofReplayNamespace,
        replayKey: String,
        now: Instant,
        retainUntil: Instant,
    ): Boolean = mutex.withLock {
        val key = namespace.storageKey(replayKey)
        // Proof validity uses whole seconds. A sweep per second suffices even during a burst.
        if (now.epochSeconds > lastPrunedSecond) {
            retainUntilByKey.entries.removeAll { it.value <= now }
            lastPrunedSecond = now.epochSeconds
        }
        if (key in retainUntilByKey) return@withLock false
        if (retainUntilByKey.size >= capacity) {
            throw ProofReplayCapacityExceededException()
        }
        retainUntilByKey[key] = retainUntil
        true
    }
}

internal class ProofReplayCapacityExceededException : IllegalStateException("Proof replay cache is full")
