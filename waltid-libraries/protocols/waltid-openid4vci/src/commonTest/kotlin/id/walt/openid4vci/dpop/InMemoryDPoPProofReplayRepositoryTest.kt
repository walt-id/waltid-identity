package id.walt.openid4vci.dpop

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class InMemoryDPoPProofReplayRepositoryTest {
    @Test
    fun keepsLiveProofsWhenFullAndReusesExpiredCapacity() = runTest {
        val repository = InMemoryDPoPProofReplayRepository(capacity = 1)
        val deadline = Instant.fromEpochSeconds(13)
        val lastValidInstant = Instant.fromEpochSeconds(12, 999_999_999)
        assertTrue(repository.recordIfUnused("first", Instant.fromEpochSeconds(10), deadline))

        val capacityError = assertFailsWith<DPoPProofReplayRepositoryUnavailableException> {
            repository.recordIfUnused("second", lastValidInstant, Instant.fromEpochSeconds(15))
        }
        assertEquals("DPoP proof replay cache is full", capacityError.message)

        assertFalse(repository.recordIfUnused("first", lastValidInstant, deadline))
        assertTrue(repository.recordIfUnused("second", deadline, Instant.fromEpochSeconds(16)))
    }
}
