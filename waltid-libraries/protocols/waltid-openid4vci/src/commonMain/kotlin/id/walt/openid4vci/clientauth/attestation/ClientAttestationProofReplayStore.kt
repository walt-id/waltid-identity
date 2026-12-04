package id.walt.openid4vci.clientauth.attestation

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock
import kotlin.time.Instant

/** Share one store across verifier instances for an authorization server. */
fun interface ClientAttestationProofReplayStore {
    /** Atomically records a proof's first use and retains its identifier through the acceptance window. */
    suspend fun recordIfNew(proofId: String, expiresAt: Instant): Boolean
}

class InMemoryClientAttestationProofReplayStore(
    private val clock: () -> Instant = { Clock.System.now() },
) : ClientAttestationProofReplayStore {
    private val proofs = mutableMapOf<String, Instant>()
    private val lock = SynchronizedObject()

    override suspend fun recordIfNew(proofId: String, expiresAt: Instant): Boolean = synchronized(lock) {
        val now = clock()
        proofs.entries.removeAll { it.value <= now }
        if (expiresAt <= now || proofId in proofs) return@synchronized false
        proofs[proofId] = expiresAt
        true
    }
}
