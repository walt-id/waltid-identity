package id.walt.openid4vci.repository.replay

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class InMemoryProofReplayRepositoryTest {
    @Test
    fun keepsLiveProofsWhenFullAndReusesExpiredCapacity() = runTest {
        val repository = InMemoryProofReplayRepository(capacity = 1)
        val deadline = Instant.fromEpochSeconds(13)
        val lastValidInstant = Instant.fromEpochSeconds(12, 999_999_999)
        assertTrue(repository.recordIfUnused(ProofReplayNamespace.DPOP, "first", Instant.fromEpochSeconds(10), deadline))

        val capacityError = assertFailsWith<ProofReplayCapacityExceededException> {
            repository.recordIfUnused(ProofReplayNamespace.DPOP, "second", lastValidInstant, Instant.fromEpochSeconds(15))
        }
        assertEquals("Proof replay cache is full", capacityError.message)

        assertFalse(repository.recordIfUnused(ProofReplayNamespace.DPOP, "first", lastValidInstant, deadline))
        val nextDeadline = Instant.fromEpochSeconds(16)
        assertTrue(repository.recordIfUnused(ProofReplayNamespace.DPOP, "first", deadline, nextDeadline))
        assertTrue(repository.recordIfUnused(ProofReplayNamespace.DPOP, "second", nextDeadline, Instant.fromEpochSeconds(20)))
    }
}
