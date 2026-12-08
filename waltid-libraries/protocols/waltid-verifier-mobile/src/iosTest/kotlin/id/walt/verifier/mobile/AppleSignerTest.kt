package id.walt.verifier.mobile

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class AppleSignerTest {
    @Test
    fun cancellationStopsNativeSigningAndIgnoresLateCompletion() = runTest {
        val pending = CompletableDeferred<AppleSigningCompletion>()
        var cancellations = 0
        val identity = bridgedReaderIdentity(emptyList()) { _, complete ->
            pending.complete(complete)
            AppleSigningTask { cancellations++ }
        }
        val signing = async { identity.sign(byteArrayOf(1)) }
        val complete = pending.await()
        signing.cancelAndJoin()
        complete.complete(ByteArray(64))
        assertEquals(1, cancellations)
        assertTrue(signing.isCancelled)
    }

    @Test
    fun synchronousNativeFailureCannotBecomeAnUnsignedRequest() = runTest {
        val identity = bridgedReaderIdentity(emptyList()) { _, complete ->
            complete.complete(null)
            AppleSigningTask {}
        }
        assertFailsWith<IllegalStateException> { identity.sign(byteArrayOf(1)) }
    }
}
