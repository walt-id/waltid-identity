package id.walt.openid4vci.dpop

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DPoPProofReplayCacheTest {
    @Test
    fun keepsLiveProofsWhenFullAndReusesExpiredCapacity() = runTest {
        val cache = DPoPProofReplayCache(capacity = 1)
        cache.record("key", "first", now = 10, expiresAt = 12)

        val capacityError = assertFailsWith<DPoPReplayCacheFullException> {
            cache.record("key", "second", now = 12, expiresAt = 14)
        }
        assertEquals("DPoP proof replay cache is full", capacityError.message)

        val duplicate = assertFailsWith<IllegalArgumentException> {
            cache.record("key", "first", now = 12, expiresAt = 12)
        }
        assertEquals("DPoP token proof has already been used", duplicate.message)

        cache.record("key", "second", now = 13, expiresAt = 15)
    }
}
