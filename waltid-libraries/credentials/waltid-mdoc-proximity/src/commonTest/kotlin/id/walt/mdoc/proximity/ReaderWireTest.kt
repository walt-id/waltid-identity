@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.KeyUsageExtension
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import id.walt.cose.coseCompliantCbor
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.session.SessionEstablishment
import id.walt.mdoc.objects.session.SessionData
import id.walt.mdoc.objects.session.SessionStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlin.test.*

class ReaderWireTest {
    private val request = listOf(ReaderDocumentRequest("example", listOf(ReaderElementRequest("ns", "field"))))

    private suspend fun deviceKey() = CryptoRuntime(defaultSoftwareKeyProviders()).generateMdocTestKey("device", setOf(KeyUsage.KEY_AGREEMENT))

    private suspend fun engagement(key: id.walt.crypto2.keys.Key): ByteArray {
        val profile = MdocProximityProfile.ISO_18013_5_ED2_DIS_2026
        return MdocDeviceEngagementFactory().create(
            key, listOf(DeviceRetrievalMethod.Nfc(1024u, 1024u)),
            EngagementContext(profile, 1_048_576, MdocEngagementMode.Qr),
            MdocSessionCapabilities.forSession(profile, key, emptySet()),
        ).engagement.encodedCopy()
    }

    @Test
    fun decodedPeerErrorsUseNormalTerminationOnlyWhileThePeerIsWaiting() = runTest {
        withContext(Dispatchers.Default) {
            for (status in listOf(10u, 11u, 12u)) for (terminated in listOf(false, true)) {
                val key = deviceKey()
                val exact = engagement(key)
                val loop = FakeProximityLoopback.create()
                val peer = async {
                    val first = coseCompliantCbor.decodeFromByteArray<SessionEstablishment>(assertNotNull(loop.holder.receive()).toByteArray())
                    val transcript = MdocSessionHandover.Qr.createTranscript(ByteString(exact), ByteString(first.eReaderKey.serialized))
                    val cipher = MdocSessionCipher.establishForHolder(key, first.eReaderKey.value, MdocCryptoHelper.buildSessionTranscriptBytes(transcript))
                    try {
                        val response = coseCompliantCbor.encodeToByteArray(DeviceResponse(version = "1.0", status = status))
                        loop.holder.send(ByteString(coseCompliantCbor.encodeToByteArray(SessionData(cipher.encrypt(response), if (terminated) 20u else null))))
                        if (!terminated) {
                            val reply = coseCompliantCbor.decodeFromByteArray<SessionData>(assertNotNull(loop.holder.receive()).toByteArray())
                            assertEquals(SessionStatusCode.SESSION_TERMINATION, reply.statusCode)
                        }
                        assertNull(loop.holder.receive())
                    } finally { cipher.close() }
                }
                val error = assertFailsWith<ReaderResponseException> {
                    MdocReaderProtocolEngine(request, emptyList()).run(exact, MdocSessionHandover.Qr, loop.reader)
                }
                assertEquals(status, error.status)
                peer.await()
            }
        }
    }

    @Test
    fun invalidConfigurationFailsBeforeOpeningRadio() {
        val ageRequests = listOf(16, 18, 21).map { ReaderElementRequest(MDL_NAMESPACE, "age_over_$it") }
        assertFailsWith<IllegalArgumentException> {
            MdocReaderProtocolEngine(listOf(ReaderDocumentRequest(MDL_TYPE, ageRequests)), emptyList())
        }
        assertFailsWith<IllegalArgumentException> { MdocReaderProtocolEngine(request, listOf(byteArrayOf(0))) }
        assertFailsWith<IllegalArgumentException> { MdocReaderProtocolEngine(request + request, emptyList()) }
    }

    @Test
    fun issuerAnchorsMustAuthorizeCertificateSigning() = runTest {
        withContext(Dispatchers.Default) {
            val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
            try {
                val key = runtime.generateMdocTestKey("anchor", setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
                val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
                for (ca in listOf(false, true)) {
                    val certificate = X509CertificateUtil.createSelfSignedCertificate(key, algorithm) {
                        subjectDn = "CN=Invalid anchor"
                        extensionBasicConstraints { cA = ca }
                        extensionKeyUsage {
                            addKeyUsage(if (ca) KeyUsageExtension.KeyUsage.digitalSignature else KeyUsageExtension.KeyUsage.keyCertSign)
                        }
                    }
                    assertFailsWith<IllegalArgumentException> {
                        MdocReaderProtocolEngine(request, listOf(certificate.encodedDer.toByteArray()))
                    }
                }
            } finally {
                runtime.close()
            }
        }
    }

    private suspend fun readerCertificate(): ByteArray {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        return try {
            val key = runtime.generateMdocTestKey("reader", setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
            val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
            X509CertificateUtil.createSelfSignedCertificate(key, algorithm) {
                subjectDn = "CN=Test reader"
            }.encodedDer.toByteArray()
        } finally {
            runtime.close()
        }
    }

    @Test
    fun badSignerCannotSendAnUnsignedOrInvalidRequest() = runTest {
        withContext(Dispatchers.Default) {
            val loop = FakeProximityLoopback.create()
            val identity = ReaderIdentity(listOf(readerCertificate())) { ByteArray(64) }
            val engine = MdocReaderProtocolEngine(request, emptyList(), identity)
            assertFailsWith<ReaderSigningException> { engine.run(engagement(deviceKey()), MdocSessionHandover.Qr, loop.reader) }
            assertNull(loop.holder.receive())
        }
    }

    @Test
    fun disconnectCancelsPendingPlatformSignature() = runTest {
        withContext(Dispatchers.Default) {
            val loop = FakeProximityLoopback.create()
            val signing = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val identity = ReaderIdentity(listOf(readerCertificate())) {
                signing.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
            val engine = MdocReaderProtocolEngine(request, emptyList(), identity)
            val peer = async {
                signing.await()
                loop.holder.close(ProximityCloseReason.PEER_DISCONNECTED)
            }
            val failure = assertFailsWith<ProximityException> {
                engine.run(engagement(deviceKey()), MdocSessionHandover.Qr, loop.reader)
            }
            assertEquals("peer_disconnected", failure.error.code)
            assertTrue(stopped.isCompleted)
            peer.await()
        }
    }

    @Test
    fun disconnectAfterRequestIsTransportLoss() = runTest {
        withContext(Dispatchers.Default) {
            val loop = FakeProximityLoopback.create()
            val peer = async {
                assertNotNull(loop.holder.receive())
                loop.holder.close(ProximityCloseReason.PEER_DISCONNECTED)
            }
            val failure = assertFailsWith<ProximityException> {
                MdocReaderProtocolEngine(request, emptyList()).run(engagement(deviceKey()), MdocSessionHandover.Qr, loop.reader)
            }
            assertEquals("peer_disconnected", assertIs<ProximityError.Transport>(failure.error).code)
            peer.await()
        }
    }

    @Test
    fun wireFailuresReturnDistinctTerminalStatuses() = runTest {
        withContext(Dispatchers.Default) {
            val invalidTag = coseCompliantCbor.encodeToByteArray(SessionData(data = ByteArray(16)))
            for ((message, status) in listOf(
                byteArrayOf(0xff.toByte()) to SessionStatusCode.CBOR_DECODING_ERROR,
                invalidTag to SessionStatusCode.SESSION_ENCRYPTION_ERROR,
            )) {
                val loop = FakeProximityLoopback.create()
                val engine = MdocReaderProtocolEngine(request, emptyList())
                val peer = async {
                    assertNotNull(loop.holder.receive())
                    loop.holder.send(ByteString(message))
                    val terminal = assertNotNull(loop.holder.receive())
                    assertEquals(status, coseCompliantCbor.decodeFromByteArray<SessionData>(terminal.toByteArray()).statusCode)
                    assertNull(loop.holder.receive())
                }
                val stages = mutableListOf<ReaderProgress>()
                val failure = assertFailsWith<ReaderProtocolException> {
                    engine.run(engagement(deviceKey()), MdocSessionHandover.Qr, loop.reader) { stages.add(it) }
                }
                assertEquals(
                    if (status == SessionStatusCode.SESSION_ENCRYPTION_ERROR) ReaderProtocolIssue.AUTHENTICATION
                    else ReaderProtocolIssue.ENVELOPE,
                    failure.issue,
                )
                assertEquals(
                    listOf(ReaderProgress.SENDING_REQUEST, ReaderProgress.AWAITING_RESPONSE,
                        ReaderProgress.DECODING_RESPONSE, ReaderProgress.CLOSING),
                    stages,
                )
                peer.await()
                assertEquals(ProximityCloseReason.PROTOCOL_ERROR, loop.reader.awaitClosed())
            }
        }
    }

    @Test
    fun cancellationReleasesBearerAndReaderCannotRestart() = runTest {
        withContext(Dispatchers.Default) {
            val loop = FakeProximityLoopback.create()
            val engine = MdocReaderProtocolEngine(request, emptyList())
            val bytes = engagement(deviceKey())
            val exchange = async { engine.run(bytes, MdocSessionHandover.Qr, loop.reader) }
            assertNotNull(loop.holder.receive())
            exchange.cancelAndJoin()
            assertEquals(ProximityCloseReason.CANCELLED, loop.holder.awaitClosed())
            val next = FakeProximityLoopback.create()
            assertFailsWith<IllegalStateException> { engine.run(bytes, MdocSessionHandover.Qr, next.reader) }
            assertNull(next.holder.receive())
        }
    }
}
