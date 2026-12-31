package id.walt.verifierdemo

import id.walt.verifier.mobile.VerificationPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class ExchangeTimerTest {
    @Test
    fun repeatedUpdatesDoNotRestartTransferTimingAndCompletionEndsIt() {
        val clock = TestTimeSource()
        val timer = ExchangeTimer(clock)
        assertNull(timer.observe(VerificationPhase.AWAITING_RESPONSE))
        clock += 3.seconds
        assertEquals("Until first wallet data" to 3.seconds, timer.observe(VerificationPhase.RECEIVING_RESPONSE))
        clock += 4.seconds
        assertNull(timer.observe(VerificationPhase.RECEIVING_RESPONSE))
        clock += 8.seconds
        assertEquals("Bluetooth transfer" to 12.seconds, timer.observe(VerificationPhase.COMPLETED))
        assertNull(timer.observe(VerificationPhase.COMPLETED))
    }
}
