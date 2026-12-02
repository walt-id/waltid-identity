package id.walt.openid4vci.dpop

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class DPoPReplayCacheFullException : IllegalStateException("DPoP proof replay cache is full")

/** Records proof identifiers for one verifier instance for as long as each proof can be accepted. */
internal class DPoPProofReplayCache(private val capacity: Int) {
    private val mutex = Mutex()
    private val expiresAtByProof = mutableMapOf<Pair<String, String>, Long>()
    private var lastPrunedSecond = Long.MIN_VALUE

    suspend fun record(thumbprint: String, jti: String, now: Long, expiresAt: Long) = mutex.withLock {
        // Proof validity uses whole seconds. A sweep per second suffices even during a burst.
        if (now > lastPrunedSecond) {
            expiresAtByProof.entries.removeAll { it.value < now }
            lastPrunedSecond = now
        }
        val proof = thumbprint to jti
        require(proof !in expiresAtByProof) { "DPoP token proof has already been used" }
        if (expiresAtByProof.size >= capacity) throw DPoPReplayCacheFullException()
        expiresAtByProof[proof] = expiresAt
    }
}
