package id.walt.mdoc.proximity.mobile

import kotlinx.io.bytestring.ByteString
import android.content.Intent
import android.nfc.cardemulation.HostApduService
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import id.walt.mdoc.proximity.ProximityCloseReason
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class AndroidMdocHostApduServiceTest {
    @After
    fun cleanRegistry() = runBlocking {
        AndroidNfcSessionRegistry.resetForTest()
    }

    @Test
    fun rejectsNullAndUnarmedCommandsSynchronously() {
        val service = service()

        assertContentEquals(byteArrayOf(0x67, 0x00), service.processCommandApdu(null, null))
        assertContentEquals(
            byteArrayOf(0x69, 0x85.toByte()),
            service.processCommandApdu(byteArrayOf(0x00, 0xa4.toByte()), null),
        )
        assertTrue(service.responses.isEmpty())
    }

    @Test
    fun idleSelectionOnlyPromptsOncePerFieldAndNeverClaimsAnArmedSession() {
        val service = service()
        val rejected = "6985".hexToByteArray()
        for (other in listOf("00a4040002abcd", "00a4000c02e103", "00a4040007d27600")) {
            assertContentEquals(rejected, service.processCommandApdu(other.hexToByteArray(), null))
        }
        assertEquals(0, service.idleSelections)
        repeat(2) { assertContentEquals(rejected, service.processCommandApdu(SELECT_NDEF, null)) }
        assertEquals(1, service.idleSelections)
        service.onDeactivated(HostApduService.DEACTIVATION_LINK_LOSS)
        assertContentEquals(rejected, service.processCommandApdu(SELECT_NDEF.dropLast(1).toByteArray(), null))
        assertEquals(2, service.idleSelections)
        service.onDestroy()
    }

    @Test
    fun returnsImmediatelyAndSendsExactlyOneAsynchronousResponse() = runBlocking {
        val service = service()
        val router = BlockingRouter()
        val generation = AndroidNfcSessionRegistry.arm(router, Job())

        val immediate = service.processCommandApdu(byteArrayOf(0x00, 0xa4.toByte()), null)

        assertNull(immediate)
        withTimeout(TEST_TIMEOUT_MILLIS) { router.entered.await() }
        assertTrue(service.responses.isEmpty())
        router.release.complete(Unit)
        withTimeout(TEST_TIMEOUT_MILLIS) { service.responded.await() }

        assertEquals(1, service.responses.size)
        assertContentEquals(byteArrayOf(0x90.toByte(), 0x00), service.responses.single())
        AndroidNfcSessionRegistry.disarm(generation, ProximityCloseReason.COMPLETED)
    }

    @Test
    fun preservesApduArrivalOrderThroughOneBoundedAsynchronousWorker() = runBlocking {
        val service = service()
        val router = OrderedBlockingRouter()
        val generation = AndroidNfcSessionRegistry.arm(router, Job())

        assertNull(service.processCommandApdu(byteArrayOf(1), null))
        withTimeout(TEST_TIMEOUT_MILLIS) { router.firstEntered.await() }
        assertNull(service.processCommandApdu(byteArrayOf(2), null))
        router.releaseFirst.complete(Unit)

        eventually { service.responses.size == 2 }
        assertEquals(listOf(1, 2), router.commands)
        assertContentEquals(byteArrayOf(1, 0x90.toByte(), 0x00), service.responses[0])
        assertContentEquals(byteArrayOf(2, 0x90.toByte(), 0x00), service.responses[1])
        AndroidNfcSessionRegistry.disarm(generation, ProximityCloseReason.COMPLETED)
    }

    @Test
    fun fieldLossDropsAnInFlightResponseAndDeactivatesTheGeneration() = runBlocking {
        val service = service()
        val router = BlockingRouter()
        AndroidNfcSessionRegistry.arm(router, Job())
        service.processCommandApdu(byteArrayOf(0x00, 0xa4.toByte()), null)
        withTimeout(TEST_TIMEOUT_MILLIS) { router.entered.await() }

        service.onDeactivated(HostApduService.DEACTIVATION_LINK_LOSS)

        assertNull(AndroidNfcSessionRegistry.current())
        eventually { router.closeReasons == listOf(ProximityCloseReason.PEER_DISCONNECTED) }
        router.release.complete(Unit)
        assertTrue(service.responses.isEmpty())
    }

    @Test
    fun resumableFieldLossRequiresFreshApplicationSelection() = runBlocking {
        val service = service()
        val generation = AndroidNfcSessionRegistry.arm(engagementRouter(), Job())
        try {
            assertContentEquals("9000".hexToByteArray(), service.processCommandApdu(SELECT_NDEF, null))

            service.onDeactivated(HostApduService.DEACTIVATION_LINK_LOSS)

            assertTrue(AndroidNfcSessionRegistry.isCurrent(generation))
            assertContentEquals(
                "6985".hexToByteArray(),
                service.processCommandApdu("00a4000c02e103".hexToByteArray(), null),
            )
            assertContentEquals("9000".hexToByteArray(), service.processCommandApdu(SELECT_NDEF, null))
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun applicationDeselectionDisarmsAnOtherwiseResumableSession() = runBlocking {
        val service = service()
        AndroidNfcSessionRegistry.arm(engagementRouter(), Job())
        try {
            assertContentEquals("9000".hexToByteArray(), service.processCommandApdu(SELECT_NDEF, null))

            service.onDeactivated(HostApduService.DEACTIVATION_DESELECTED)

            assertNull(AndroidNfcSessionRegistry.current())
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun queuedCapabilityContainerReplyDoesNotReachTheNextNfcField() = runBlocking {
        val controller = Robolectric.buildService(FrameworkQueueMdocHostApduService::class.java).create()
        val service = controller.get()
        val framework = Messenger(service.onBind(Intent()))
        val mainLooper = shadowOf(Looper.getMainLooper())
        val firstField = FrameworkReader()
        val nextField = FrameworkReader()
        val selectCapabilityContainer = "00a4000c02e103".hexToByteArray()
        val readCapabilityContainer = "00b000000f".hexToByteArray()
        val success = "9000".hexToByteArray()
        val generation = AndroidNfcSessionRegistry.arm(engagementRouter(), Job())
        try {
            for (command in listOf(SELECT_NDEF, selectCapabilityContainer)) {
                firstField.sendCommand(framework, command)
                eventually {
                    mainLooper.idle()
                    firstField.responses.isNotEmpty()
                }
                assertContentEquals(success, firstField.responses.single())
                firstField.responses.clear()
            }

            firstField.sendCommand(framework, readCapabilityContainer)
            framework.send(Message.obtain(null, MSG_DEACTIVATED, HostApduService.DEACTIVATION_LINK_LOSS, 0))
            nextField.sendCommand(framework, SELECT_NDEF)
            mainLooper.runOneTask() // Dispatch READ BINARY while link loss and SELECT remain queued.
            if (firstField.responses.isEmpty()) {
                withTimeout(TEST_TIMEOUT_MILLIS) { service.capabilityContainerQueued.await() }
            }

            eventually {
                mainLooper.idle()
                nextField.responses.any { it.contentEquals(success) }
            }

            assertContentEquals(success, nextField.responses.first(), "First reply to the fresh SELECT")
            assertEquals(1, nextField.responses.size)
            assertTrue(AndroidNfcSessionRegistry.isCurrent(generation))
        } finally {
            controller.destroy()
        }
    }

    private fun staticSelect() = NfcHandoverCodec.encodeSelect(
        listOf(
            NfcHandoverCarrier(
                carrierRecord = NdefRecord(
                    NdefTypeNameFormat.MIME_MEDIA,
                    ByteString("application/example".encodeToByteArray()),
                    ByteString(byteArrayOf(0x30)),
                    ByteString(byteArrayOf(1)),
                ),
                auxiliaryRecords = emptyList(),
            ),
        ),
    )

    @Test
    fun secondFieldAfterHandoverCannotReopenTheChooserOrProcessAnotherPresentation() = runBlocking {
        for (fieldLostFirst in listOf(true, false)) {
            val owner = Job()
            val service = service()
            val disabled = CompletableDeferred<Unit>()
            val route = object : AndroidNfcForegroundRoute {
                override fun enable() = true
                override fun disable() = disabled.complete(Unit)
            }
            val adapter = AndroidNfcHostPlatformAdapter(
                AndroidNfcHostEnvironment { AndroidNfcHostSystemState.Ready(allApplicationsRouted = false) },
            ) { route }
            val router = NfcHostApduRouter(
                engagement = NfcEngagementApduProcessor(NfcEngagementConfiguration.Static(ByteString(staticSelect()))),
                retrieval = null,
                nfcV2 = null,
            )
            val host = (adapter.prepare(router, CoroutineScope(owner)) as NfcHostPreparation.Ready).session
            try {
                assertContentEquals("9000".hexToByteArray(), service.processCommandApdu(SELECT_NDEF, null))
                assertContentEquals("9000".hexToByteArray(), service.processCommandApdu("00a4000c02e104".hexToByteArray(), null))
                // The static handover can finish before the framework callback returns.
                // Both delivery paths must serve the same file before the field is lost.
                val reply = service.processCommandApdu("00b0000000".hexToByteArray(), null) ?: run {
                    withTimeout(TEST_TIMEOUT_MILLIS) { service.responded.await() }
                    service.responses.single()
                }
                val response = NfcResponseApdu.decode(reply)
                assertEquals(NfcStatusWord.SUCCESS, response.statusWord)
                assertContentEquals(staticSelect(), response.data.toByteArray().drop(2).toByteArray())
                if (fieldLostFirst) service.onDeactivated(HostApduService.DEACTIVATION_LINK_LOSS)
                host.close(ProximityCloseReason.HANDOVER_COMPLETED)
                assertNull(AndroidNfcSessionRegistry.current())
                assertContentEquals("6985".hexToByteArray(), service.processCommandApdu(SELECT_NDEF, null))
                assertEquals(0, service.idleSelections)
                assertTrue(!disabled.isCompleted, "Keep the foreground route through consent")
                if (fieldLostFirst) owner.cancelAndJoin() else host.close(ProximityCloseReason.COMPLETED)
                withTimeout(TEST_TIMEOUT_MILLIS) { disabled.await() }
            } finally {
                host.close(ProximityCloseReason.CANCELLED)
                owner.cancelAndJoin()
                service.onDestroy()
            }
        }
    }

    @Test
    fun finalStaticHandoverReadAwaitsHandoverOffTheFrameworkThread() = runBlocking {
        val service = service()
        val handoverEntered = CompletableDeferred<Boolean>()
        val finishHandover = CompletableDeferred<Unit>()
        val handoverSelect = staticSelect()
        val router = NfcHostApduRouter(
            engagement = NfcEngagementApduProcessor(
                NfcEngagementConfiguration.Static(ByteString(handoverSelect)),
                onHandover = {
                    handoverEntered.complete(Looper.myLooper() != Looper.getMainLooper())
                    finishHandover.await()
                },
            ),
            retrieval = null,
            nfcV2 = null,
        )
        val generation = AndroidNfcSessionRegistry.arm(router, Job())
        val success = "9000".hexToByteArray()
        try {
            assertContentEquals(success, service.processCommandApdu(SELECT_NDEF, null))
            assertContentEquals(success, service.processCommandApdu("00a4000c02e104".hexToByteArray(), null))
            assertNull(service.processCommandApdu("00b0000000".hexToByteArray(), null))
            assertTrue(withTimeout(TEST_TIMEOUT_MILLIS) { handoverEntered.await() })
            assertTrue(service.responses.isEmpty())

            finishHandover.complete(Unit)
            withTimeout(TEST_TIMEOUT_MILLIS) { service.responded.await() }
            val response = NfcResponseApdu.decode(service.responses.single())
            assertEquals(NfcStatusWord.SUCCESS, response.statusWord)
            assertContentEquals(handoverSelect, response.data.toByteArray().drop(2).toByteArray())
        } finally {
            finishHandover.complete(Unit)
            AndroidNfcSessionRegistry.disarm(generation, ProximityCloseReason.CANCELLED)
            service.onDestroy()
        }
    }

    @Test
    fun commandCancellationDoesNotKillTheServiceWorkerForTheNextGeneration() = runBlocking {
        val service = service()
        val cancelledGeneration = AndroidNfcSessionRegistry.arm(CancellingRouter(), Job())

        assertNull(service.processCommandApdu(byteArrayOf(1), null))
        eventually { service.responses.size == 1 }
        assertContentEquals(byteArrayOf(0x6f, 0x00), service.responses.single())
        AndroidNfcSessionRegistry.disarm(cancelledGeneration, ProximityCloseReason.CANCELLED)

        val nextGeneration = AndroidNfcSessionRegistry.arm(RecordingRouter(), Job())
        service.onDeactivated(HostApduService.DEACTIVATION_LINK_LOSS)
        assertTrue(AndroidNfcSessionRegistry.isCurrent(nextGeneration))
        assertNull(service.processCommandApdu(byteArrayOf(2), null))
        eventually { service.responses.size == 2 }
        assertContentEquals(byteArrayOf(0x90.toByte(), 0x00), service.responses.last())
        AndroidNfcSessionRegistry.disarm(nextGeneration, ProximityCloseReason.COMPLETED)
    }

    @Test
    fun lateFieldLossCannotCloseANewerGeneration() = runBlocking {
        val service = service()
        val first = AndroidNfcSessionRegistry.arm(RecordingRouter(), Job())

        assertNull(service.processCommandApdu(byteArrayOf(1), null))
        eventually { service.responses.size == 1 }
        AndroidNfcSessionRegistry.disarm(first, ProximityCloseReason.COMPLETED)

        val secondRouter = RecordingRouter()
        val second = AndroidNfcSessionRegistry.arm(secondRouter, Job())
        assertContentEquals(
            byteArrayOf(0x69, 0x85.toByte()),
            service.processCommandApdu(byteArrayOf(2), null),
        )

        service.onDeactivated(HostApduService.DEACTIVATION_LINK_LOSS)

        assertTrue(AndroidNfcSessionRegistry.isCurrent(second))
        assertTrue(secondRouter.closeReasons.isEmpty())
        assertNull(service.processCommandApdu(byteArrayOf(3), null))
        eventually { service.responses.size == 2 }
        AndroidNfcSessionRegistry.disarm(second, ProximityCloseReason.COMPLETED)
    }

    @Test
    fun serviceDestructionReleasesTheActiveGeneration() = runBlocking {
        val service = service()
        val router = RecordingRouter()
        AndroidNfcSessionRegistry.arm(router, Job())
        assertNull(service.processCommandApdu(byteArrayOf(1), null))
        eventually { service.responses.size == 1 }

        service.onDestroy()

        assertNull(AndroidNfcSessionRegistry.current())
        eventually { router.closeReasons == listOf(ProximityCloseReason.PLATFORM_UNAVAILABLE) }
    }

    @Test
    fun staleServiceDestructionCannotCloseANewerGeneration() = runBlocking {
        val service = service()
        val first = AndroidNfcSessionRegistry.arm(RecordingRouter(), Job())
        assertNull(service.processCommandApdu(byteArrayOf(1), null))
        eventually { service.responses.size == 1 }
        AndroidNfcSessionRegistry.disarm(first, ProximityCloseReason.COMPLETED)
        val secondRouter = RecordingRouter()
        val second = AndroidNfcSessionRegistry.arm(secondRouter, Job())

        service.onDestroy()

        assertTrue(AndroidNfcSessionRegistry.isCurrent(second))
        assertTrue(secondRouter.closeReasons.isEmpty())
        AndroidNfcSessionRegistry.disarm(second, ProximityCloseReason.COMPLETED)
    }

    @Test
    fun successfulCloseKeepsRoutingUntilTheLastResponseFragmentIsSent() = runBlocking {
        val service = service()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val router = object : RecordingRouter() {
            override suspend fun process(command: ByteArray): ByteString {
                if (command[1] == 0xc3.toByte()) {
                    entered.complete(Unit)
                    release.await()
                    return ByteString(byteArrayOf(0x53, 0x02, 0x61, 0x02))
                }
                return ByteString(byteArrayOf(0x11, 0x22, 0x90.toByte(), 0))
            }
        }
        val generation = AndroidNfcSessionRegistry.arm(router, Job())
        assertNull(service.processCommandApdu(byteArrayOf(0, 0xc3.toByte(), 0, 0, 1, 0x53, 2), null))
        withTimeout(TEST_TIMEOUT_MILLIS) { entered.await() }
        val closing = async(start = CoroutineStart.UNDISPATCHED) {
            AndroidNfcSessionRegistry.disarm(generation, ProximityCloseReason.COMPLETED)
        }
        try {
            assertTrue(AndroidNfcSessionRegistry.isCurrent(generation), "Close must not drop an in-flight ENVELOPE")
            assertTrue(closing.isActive)
            release.complete(Unit)
            eventually { service.responses.size == 1 }
            assertTrue(AndroidNfcSessionRegistry.isCurrent(generation), "61xx still requires GET RESPONSE")
            assertTrue(closing.isActive)
            assertNull(service.processCommandApdu(byteArrayOf(0, 0xc0.toByte(), 0, 0, 2), null))
            withTimeout(TEST_TIMEOUT_MILLIS) { closing.await() }
            assertEquals(2, service.responses.size)
            assertContentEquals(byteArrayOf(0x11, 0x22, 0x90.toByte(), 0), service.responses.last())
            assertNull(AndroidNfcSessionRegistry.current())
            assertEquals(listOf(ProximityCloseReason.COMPLETED), router.closeReasons)
        } finally {
            release.complete(Unit)
            closing.cancelAndJoin()
        }
    }

    @Test
    fun closeJoinsFieldLossCleanupBeforeFreshAdmission() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val router = object : RecordingRouter() {
            override suspend fun deactivate(reason: ProximityCloseReason) {
                entered.complete(Unit)
                release.await()
                super.deactivate(reason)
            }
        }
        val first = AndroidNfcSessionRegistry.arm(router, Job())
        AndroidNfcSessionRegistry.requestDisarm(first, ProximityCloseReason.PEER_DISCONNECTED)
        try {
            withTimeout(TEST_TIMEOUT_MILLIS) { entered.await() }
            assertNull(AndroidNfcSessionRegistry.current())
            val closing = async(start = CoroutineStart.UNDISPATCHED) {
                AndroidNfcSessionRegistry.disarm(first, ProximityCloseReason.CANCELLED)
            }
            assertTrue(closing.isActive)
            release.complete(Unit)
            withTimeout(TEST_TIMEOUT_MILLIS) { closing.await() }
            assertEquals(listOf(ProximityCloseReason.PEER_DISCONNECTED), router.closeReasons)
            val next = AndroidNfcSessionRegistry.arm(RecordingRouter(), Job())
            AndroidNfcSessionRegistry.disarm(next, ProximityCloseReason.CANCELLED)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun frameworkSendFailureReleasesRoutingAndTheWorkerServesAFreshGeneration() = runBlocking {
        val service = service()
        service.failNextSend = true
        val failed = RecordingRouter()
        AndroidNfcSessionRegistry.arm(failed, Job())
        assertNull(service.processCommandApdu(byteArrayOf(1), null))
        eventually { failed.closeReasons.isNotEmpty() }
        assertEquals(listOf(ProximityCloseReason.PLATFORM_UNAVAILABLE), failed.closeReasons)
        assertNull(AndroidNfcSessionRegistry.current())
        assertTrue(service.responses.isEmpty())
        service.onDeactivated(HostApduService.DEACTIVATION_LINK_LOSS)
        val fresh = AndroidNfcSessionRegistry.arm(RecordingRouter(), Job())
        assertNull(service.processCommandApdu(byteArrayOf(2), null))
        eventually { service.responses.size == 1 }
        assertContentEquals(byteArrayOf(0x90.toByte(), 0), service.responses.single())
        AndroidNfcSessionRegistry.disarm(fresh, ProximityCloseReason.COMPLETED)
    }

    private fun engagementRouter() = NfcHostApduRouter(
        engagement = NfcEngagementApduProcessor(
            NfcEngagementConfiguration.Negotiated { error("No handover was requested") },
        ),
        retrieval = null,
        nfcV2 = null,
    )

    private fun service(): RecordingMdocHostApduService =
        Robolectric.buildService(RecordingMdocHostApduService::class.java).create().get()

    private suspend fun eventually(condition: () -> Boolean) {
        withTimeout(TEST_TIMEOUT_MILLIS) {
            while (!condition()) yield()
        }
    }

    private open class RecordingRouter : AndroidNfcSessionRegistry.Router {
        val closeReasons = CopyOnWriteArrayList<ProximityCloseReason>()

        override suspend fun process(command: ByteArray): ByteString =
            ByteString(byteArrayOf(0x90.toByte(), 0x00))

        override suspend fun deactivate(reason: ProximityCloseReason) {
            closeReasons += reason
        }
    }

    private class BlockingRouter : RecordingRouter() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun process(command: ByteArray): ByteString {
            entered.complete(Unit)
            release.await()
            return super.process(command)
        }
    }

    private class CancellingRouter : RecordingRouter() {
        override suspend fun process(command: ByteArray): ByteString =
            throw CancellationException("Current NFC command was cancelled")
    }

    private class OrderedBlockingRouter : AndroidNfcSessionRegistry.Router {
        val commands = CopyOnWriteArrayList<Int>()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        override suspend fun process(command: ByteArray): ByteString {
            val value = command.single().toInt()
            commands += value
            if (value == 1) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            return ByteString(byteArrayOf(value.toByte(), 0x90.toByte(), 0x00))
        }

        override suspend fun deactivate(reason: ProximityCloseReason) = Unit
    }

    private class FrameworkReader {
        val responses = mutableListOf<ByteArray>()
        // Use the Binder proxy so Android parcels the reply as it would for the NFC system process.
        private val messenger = Messenger(object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                data.enforceInterface("android.os.IMessenger")
                val message = requireNotNull(data.readTypedObject(Message.CREATOR))
                assertEquals(MSG_RESPONSE_APDU, message.what)
                responses += requireNotNull(message.data.getByteArray(KEY_DATA))
                return true
            }
        })

        fun sendCommand(framework: Messenger, command: ByteArray) {
            framework.send(Message.obtain(null, MSG_COMMAND_APDU).apply {
                replyTo = messenger
                data = Bundle().apply { putByteArray(KEY_DATA, command) }
            })
        }
    }

    private companion object {
        const val TEST_TIMEOUT_MILLIS = 2_000L
        val SELECT_NDEF = "00a4040007d276000085010100".hexToByteArray()

        // HostApduService's Messenger protocol on the Robolectric API 35 framework.
        const val MSG_COMMAND_APDU = 0
        const val MSG_RESPONSE_APDU = 1
        const val MSG_DEACTIVATED = 2
        const val KEY_DATA = "data"
    }
}

class RecordingMdocHostApduService : AndroidMdocHostApduService() {
    var idleSelections = 0
    override fun onIdleNdefSelected() { idleSelections++ }

    val responses = CopyOnWriteArrayList<ByteArray>()
    val responded = CompletableDeferred<Unit>()

    @Volatile var failNextSend = false

    override fun sendResponse(response: ByteArray) {
        if (failNextSend) {
            failNextSend = false
            throw IllegalStateException("Synthetic framework send failure")
        }
        responses += response.copyOf()
        responded.complete(Unit)
    }
}

class FrameworkQueueMdocHostApduService : AndroidMdocHostApduService() {
    val capabilityContainerQueued = CompletableDeferred<Unit>()

    override fun sendResponse(response: ByteArray) {
        super.sendResponse(response)
        if (response.size > 2) capabilityContainerQueued.complete(Unit)
    }
}
