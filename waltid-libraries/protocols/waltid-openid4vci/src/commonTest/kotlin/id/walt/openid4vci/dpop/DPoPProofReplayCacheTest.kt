package id.walt.openid4vci.dpop

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class DPoPProofReplayCacheTest {
    @Test
    fun keepsLiveProofsWhenFullAndReusesExpiredCapacity() = runTest {
        val cache = DPoPProofReplayCache(capacity = 1)
        val deadline = Instant.fromEpochSeconds(13)
        val lastValidInstant = Instant.fromEpochSeconds(12, 999_999_999)
        assertTrue(cache.recordIfUnused("first", Instant.fromEpochSeconds(10), deadline))

        val capacityError = assertFailsWith<DPoPReplayCacheFullException> {
            cache.recordIfUnused("second", lastValidInstant, Instant.fromEpochSeconds(15))
        }
        assertEquals("DPoP proof replay cache is full", capacityError.message)

        assertFalse(cache.recordIfUnused("first", lastValidInstant, deadline))
        assertTrue(cache.recordIfUnused("second", deadline, Instant.fromEpochSeconds(16)))
    }
}
