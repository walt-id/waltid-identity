package id.walt.verifierdemo

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BluetoothDecisionTest {
    @Test
    fun cancelledDecisionCannotResumeARestartedExchange() = runBlocking {
        val host = object : DemoAppleHost {
            var pending: (() -> Unit)? = null
            override fun requestBluetooth(onDecision: () -> Unit) { pending = onDecision }
            override fun cancelBluetoothRequest() { pending = null }
            override fun publicKeyPem(): String? = error("Unsigned")
            override fun sign(payload: ByteArray): ByteArray? = error("Unsigned")
        }
        var starts = 0
        fun start() = launch(start = CoroutineStart.UNDISPATCHED) {
            host.awaitBluetoothDecision()
            starts++
        }

        val first = start()
        val lateDecision = checkNotNull(host.pending)
        first.cancelAndJoin()
        assertNull(host.pending)

        val second = start()
        lateDecision()
        yield()
        assertEquals(0, starts)
        checkNotNull(host.pending).invoke()
        second.join()
        assertEquals(1, starts)
        assertNull(host.pending)
    }
}
