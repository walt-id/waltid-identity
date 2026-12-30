@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.verifier.mobile

import id.walt.cose.coseCompliantCbor
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.engagement.BlePeripheralMode
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.objects.session.SessionData
import id.walt.mdoc.objects.session.SessionEstablishment
import id.walt.mdoc.proximity.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlin.io.encoding.Base64
import id.walt.mdoc.proximity.mobile.ReaderEngagement
import id.walt.mdoc.proximity.mobile.ReaderTransport
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class VerifierSessionTest {
    private val request = ProximityVerificationConfiguration(
        listOf(RequestedDocument("org.iso.18013.5.1.mDL", listOf(RequestedElement("org.iso.18013.5.1", "age_over_18")))),
        emptyList(), Engagement.QR,
    )

    private enum class Termination(val errorStatus: UInt) {
        BY_HOLDER(10u),
        BY_READER(10u),
        WRITE_FAILURE(12u),
        TRANSPORT_TIMEOUT(11u),
        STALLED_WRITE(12u),
        CANCEL_DURING_WRITE(10u),
    }

    private class ReaderConnection(
        private val connection: ProximityConnection,
        private val termination: Termination,
    ) : ProximityConnection by connection {
        val attempted = CompletableDeferred<SessionData>()
        private var established = false

        override suspend fun send(message: ByteString) {
            if (!established) {
                established = true
                return connection.send(message)
            }
            attempted.complete(coseCompliantCbor.decodeFromByteArray<SessionData>(message.toByteArray()))
            when (termination) {
                Termination.WRITE_FAILURE -> throw ProximityException(
                    ProximityError.Transport("peer_disconnected", "Holder disconnected")
                )
                Termination.TRANSPORT_TIMEOUT -> withTimeout(0L) { awaitCancellation() }
                Termination.STALLED_WRITE, Termination.CANCEL_DURING_WRITE -> awaitCancellation()
                else -> connection.send(message)
            }
        }
    }

    @Test
    fun encryptedHolderErrorSurvivesBestEffortTermination() = checkTermination { it.errorStatus }

    @Test
    fun successfulDeviceResponseSurvivesBestEffortTermination() = checkTermination { 0u }

    private fun checkTermination(statusFor: (Termination) -> UInt) = runTest {
        withContext(Dispatchers.Default) {
            val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
            try {
                val key = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
                    KeyId("holder"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.KEY_AGREEMENT),
                ))
                val profile = MdocProximityProfile.ISO_18013_5_ED2_DIS_2026
                val exact = MdocDeviceEngagementFactory().create(
                    key, listOf(DeviceRetrievalMethod.Ble(peripheralMode = BlePeripheralMode(kotlin.uuid.Uuid.random().toByteArray()))),
                    EngagementContext(profile, 1_048_576, MdocEngagementMode.Qr),
                    MdocSessionCapabilities.forSession(profile, key, emptySet()),
                ).engagement.encodedCopy()
                for (termination in Termination.entries) {
                    val walletStatus = statusFor(termination)
                    val loop = FakeProximityLoopback.create()
                    val reader = ReaderConnection(loop.reader, termination)
                    val verifier = MobileVerifier(TestRadio(reader))
                    try {
                        val session = verifier.startProximityVerification(request)
                        session.state.first { it.phase == VerificationPhase.AWAITING_ENGAGEMENT }
                        assertTrue(session.submitQr("mdoc:" + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(exact)))
                        val first = coseCompliantCbor.decodeFromByteArray<SessionEstablishment>(assertNotNull(loop.holder.receive()).toByteArray())
                        val transcript = MdocSessionHandover.Qr.createTranscript(ByteString(exact), ByteString(first.eReaderKey.serialized))
                        val cipher = MdocSessionCipher.establishForHolder(key, first.eReaderKey.value, MdocCryptoHelper.buildSessionTranscriptBytes(transcript))
                        try {
                            val response = coseCompliantCbor.encodeToByteArray(DeviceResponse(version = "1.0", status = walletStatus))
                            val status = if (termination == Termination.BY_HOLDER) 20u else null
                            loop.holder.send(ByteString(coseCompliantCbor.encodeToByteArray(SessionData(cipher.encrypt(response), status))))
                            if (termination == Termination.CANCEL_DURING_WRITE) {
                                assertEquals(20u, reader.attempted.await().status)
                                session.close()
                                assertEquals(VerificationPhase.CANCELLED, session.state.value.phase)
                                assertEquals(ProximityCloseReason.CANCELLED, reader.awaitClosed())
                                continue
                            }
                            val state = session.state.first {
                                it.phase in setOf(VerificationPhase.COMPLETED, VerificationPhase.FAILED, VerificationPhase.CANCELLED)
                            }
                            if (termination == Termination.BY_HOLDER) {
                                assertFalse(reader.attempted.isCompleted)
                            } else {
                                assertEquals(20u, reader.attempted.getCompleted().status)
                            }
                            if (walletStatus == 0u) {
                                assertEquals(VerificationPhase.COMPLETED, state.phase, termination.name)
                                assertNull(state.failure)
                                // A decoded empty response still evaluates the requested fields.
                                val result = assertNotNull(state.result)
                                assertEquals(VerificationVerdict.DECLINED, result.verdict)
                                assertEquals("missing", result.documents.single().elements.single().source)
                            } else {
                                assertEquals(VerificationPhase.FAILED, state.phase, termination.name)
                                assertEquals(VerificationFailure.PEER_RESPONSE, state.failure, termination.name)
                                assertEquals("Wallet returned DeviceResponse status $walletStatus", state.message)
                                assertNull(state.result)
                            }
                            assertEquals(ProximityCloseReason.COMPLETED, reader.awaitClosed(), termination.name)
                        } finally { cipher.close() }
                    } finally { verifier.close() }
                }
            } finally { runtime.close() }
        }
    }

    @Test
    fun permissionRetryAndSingleUseQr() = runTest {
        val radio = TestRadio().apply { blocked = true }
        val verifier = MobileVerifier(radio, StandardTestDispatcher(testScheduler))
        val session = verifier.startProximityVerification(request)
        runCurrent()
        assertEquals(VerificationPhase.PREREQUISITES_REQUIRED, session.state.value.phase)
        assertFalse(session.submitQr("premature"))
        radio.blocked = false
        assertTrue(session.retryPrerequisites())
        runCurrent()
        assertEquals(VerificationPhase.AWAITING_ENGAGEMENT, session.state.value.phase)
        assertFalse(session.retryPrerequisites())
        assertTrue(session.submitQr("invalid"))
        assertFalse(session.submitQr("duplicate"))
        runCurrent()
        assertEquals(VerificationFailure.INVALID_ENGAGEMENT, session.state.value.failure)
        session.close()
        assertEquals(VerificationPhase.FAILED, session.state.value.phase)
        verifier.close()
    }

    @Test
    fun preservesFailureCategoryWithoutExposingPeerDiagnostics() = runTest {
        for ((problem, expected) in listOf(
            ProximityError.Protocol("truncated_ble_message", "private payload") to VerificationFailure.TRANSPORT,
            ProximityError.Transport("ble_inactivity_timeout", "private payload") to VerificationFailure.TIMEOUT,
            ProximityError.Protocol("malformed", "private payload") to VerificationFailure.PROTOCOL,
            ProximityError.Transport("peer_disconnected", "private payload") to VerificationFailure.TRANSPORT,
            ProximityError.Transport("nfc_busy", "private payload") to VerificationFailure.TRANSPORT,
            ProximityError.Transport("nfc_timeout", "private payload") to VerificationFailure.TIMEOUT,
            ProximityError.Transport("ble_service_changed", "private payload") to VerificationFailure.TRANSPORT,
        )) {
            val radio = object : ReaderTransport by TestRadio() {
                override suspend fun readNfc(central: Boolean, peripheral: Boolean): ReaderEngagement =
                    throw ProximityException(problem)
            }
            val verifier = MobileVerifier(radio, StandardTestDispatcher(testScheduler))
            val session = verifier.startProximityVerification(request.copy(engagement = Engagement.NFC))
            advanceUntilIdle()
            val result = session.state.value
            assertEquals(VerificationPhase.FAILED, result.phase)
            assertEquals(expected, result.failure)
            assertFalse(result.message.orEmpty().contains(problem.message))
            when (problem.code) {
                "truncated_ble_message" -> assertContains(result.message.orEmpty(), "incomplete")
                "ble_inactivity_timeout" -> assertContains(result.message.orEmpty(), "Bluetooth")
                "nfc_busy" -> assertContains(result.message.orEmpty(), "NFC is busy")
                "ble_service_changed" -> assertContains(result.message.orEmpty(), "Bluetooth")
            }
            verifier.close()
        }
    }

    @Test
    fun closeWaitsForRadioCleanupAndOldSessionCannotAffectRestart() = runTest {
        val radio = TestRadio()
        val verifier = MobileVerifier(radio, StandardTestDispatcher(testScheduler))
        val first = verifier.startProximityVerification(request.copy(engagement = Engagement.NFC))
        runCurrent()
        assertTrue(radio.reading)
        assertFailsWith<IllegalStateException> { verifier.startProximityVerification(request) }
        first.close()
        assertFalse(radio.reading)
        assertEquals(VerificationPhase.CANCELLED, first.state.value.phase)
        val next = verifier.startProximityVerification(request)
        runCurrent()
        first.close()
        assertFalse(first.submitQr("stale"))
        assertEquals(VerificationPhase.AWAITING_ENGAGEMENT, next.state.value.phase)
        verifier.close()
        assertEquals(VerificationPhase.CANCELLED, next.state.value.phase)
        assertFailsWith<IllegalStateException> { verifier.startProximityVerification(request) }
    }

    @Test
    fun immediateCancellationAndTimeoutReleaseOwnership() = runTest {
        val radio = TestRadio()
        val verifier = MobileVerifier(radio, StandardTestDispatcher(testScheduler))
        val cancelled = verifier.startProximityVerification(request)
        cancelled.close()
        assertEquals(VerificationPhase.CANCELLED, cancelled.state.value.phase)
        val timed = verifier.startProximityVerification(request.copy(engagement = Engagement.NFC, timeoutSeconds = 1))
        advanceUntilIdle()
        assertFalse(radio.reading)
        assertEquals(VerificationFailure.TIMEOUT, timed.state.value.failure)
        verifier.startProximityVerification(request).close()
        verifier.close()
    }

    @Test
    fun cancelledHostStillClosesVerifierDuringConcurrentStart() = runTest {
        val verifier = MobileVerifier(TestRadio(), StandardTestDispatcher(testScheduler))
        // Trigger lifecycle teardown while start is snapshotting the request under its lock.
        var closing = false
        val documents = object : AbstractList<RequestedDocument>() {
            override val size = 1
            override fun get(index: Int): RequestedDocument {
                if (!closing) {
                    closing = true
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        cancel()
                        verifier.close()
                    }
                }
                return request.documents[index]
            }
        }
        val session = verifier.startProximityVerification(request.copy(documents = documents))
        runCurrent()
        assertEquals(VerificationPhase.CANCELLED, session.state.value.phase)
        assertFailsWith<IllegalStateException> { verifier.startProximityVerification(request) }
    }

    private class TestRadio(private val connection: ProximityConnection? = null) : ReaderTransport {
        var blocked = false
        var reading = false
        override suspend fun unavailableReason(nfc: Boolean, central: Boolean, peripheral: Boolean): ProximityError? =
            if (blocked) ProximityError.Capability("permission", "Grant Bluetooth") else null

        override suspend fun readNfc(central: Boolean, peripheral: Boolean): ReaderEngagement {
            reading = true
            try {
                awaitCancellation()
            } finally {
                reading = false
            }
        }

        override suspend fun connect(engagement: ReaderEngagement, central: Boolean, peripheral: Boolean): ProximityConnection =
            connection ?: error("Unexpected radio connection")
    }
}
