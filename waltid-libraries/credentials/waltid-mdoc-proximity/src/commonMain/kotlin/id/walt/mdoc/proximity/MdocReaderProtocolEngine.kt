@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity

import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.KeyUsageExtension
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.engagement.DeviceEngagement
import id.walt.mdoc.objects.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray

/**
 * Single-use conventional reader. Takes ownership of the connected bearer for the entire exchange.
 * `issuerRoots` contains independently provisioned DER issuer CA certificates. Each must authorize
 * certificate signing. Verification also checks the anchor validity period, even for an omitted root.
 */
class MdocReaderProtocolEngine(
    request: List<ReaderDocumentRequest>,
    issuerRoots: List<ByteArray>,
    private val identity: ReaderIdentity? = null,
    private val policies: ReaderPolicies = ReaderPolicies(),
) {
    private val limits = MdocProximityLimits()
    private val timeouts = MdocProximityTimeouts()
    private val documents = request.snapshotRequests(limits)
    // Trust stores may pin an exact leaf and do not apply chain validators to an omitted anchor.
    private val anchors = issuerRoots.map { bytes ->
        parseReaderCertificate(bytes).also { root ->
            require(root.data.extensionBasicConstraints?.cA == true &&
                root.data.extensionKeyUsage?.keyPurposeIdList?.contains(KeyUsageExtension.KeyUsage.keyCertSign) == true
            ) { "Issuer roots must be CA certificates with certificate signing usage" }
        }
    }
    private val started = MutableStateFlow(false)

    suspend fun run(
        deviceEngagement: ByteArray,
        handover: MdocSessionHandover,
        connection: ProximityConnection,
        onProgress: (ReaderProgress) -> Unit = {},
    ): ReaderResult {
        var reason = ProximityCloseReason.PROTOCOL_ERROR
        try {
            check(started.compareAndSet(false, true)) { "Reader already started" }
            val exact = ByteString(deviceEngagement)
            return withTimeout(timeouts.totalSession) {
                exchange(exact, handover, connection, onProgress)
            }.also { reason = ProximityCloseReason.COMPLETED }
        } catch (cancelled: CancellationException) {
            reason = if (cancelled is TimeoutCancellationException) ProximityCloseReason.TIMEOUT else ProximityCloseReason.CANCELLED
            throw cancelled
        } catch (failure: ReaderResponseException) {
            reason = ProximityCloseReason.COMPLETED
            throw failure
        } catch (failure: ProximityException) {
            if (failure.error is ProximityError.Transport && failure.error.code == "peer_disconnected") {
                reason = ProximityCloseReason.PEER_DISCONNECTED
            }
            throw failure
        } finally {
            withContext(NonCancellable) {
                try { onProgress(ReaderProgress.CLOSING) } finally { connection.close(reason) }
            }
        }
    }

    private suspend fun exchange(
        exact: ByteString,
        handover: MdocSessionHandover,
        connection: ProximityConnection,
        progress: (ReaderProgress) -> Unit,
    ): ReaderResult {
        val engagement = wire(ReaderProtocolIssue.ENGAGEMENT) {
            limits.requireEngagementOrHandover(exact)
            when (handover) {
                MdocSessionHandover.Qr -> Unit
                is MdocSessionHandover.NfcConnection -> {
                    limits.requireEngagementOrHandover(handover.handoverSelect)
                    handover.handoverRequest?.let(limits::requireEngagementOrHandover)
                }
                is MdocSessionHandover.ProvisionalNfcV2 -> error("Unsupported handover")
            }
            decode<DeviceEngagement>(exact.toByteArray())
        }
        // A private runtime per exchange keeps the ephemeral key out of application key stores.
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        var ephemeral: Key? = null
        try {
            val key = runtime.generateSoftwareKey(
                GenerateSoftwareKeyRequest(KeyId("reader"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.KEY_AGREEMENT))
            )
            ephemeral = key
            val publicKey = (requireNotNull(key.capabilities.publicKeyExporter).exportPublicKey() as EncodedKey.Jwk).toCoseKey()
            val encoded = coseCompliantCbor.encodeToByteArray(publicKey)
            val transcript = handover.createTranscript(exact, ByteString(encoded))
            val cipher = wire(ReaderProtocolIssue.SESSION_KEY) {
                MdocSessionCipher.establishForReader(
                    key, engagement.security.eDeviceKey.value, MdocCryptoHelper.buildSessionTranscriptBytes(transcript)
                )
            }
            try {
                progress(ReaderProgress.SENDING_REQUEST)
                val request = withTimeout(timeouts.keyAuthorization) {
                    whileConnected(connection, "holder") { buildReaderRequest(documents, transcript, identity, runtime) }
                }
                limits.requireRequest(ByteString(request))
                val first = SessionEstablishment(ByteStringWrapper(publicKey, encoded), cipher.encrypt(request))
                val bytes = ByteString(coseCompliantCbor.encodeToByteArray(first))
                limits.requireSessionMessage(bytes)
                connection.send(bytes)
                progress(ReaderProgress.AWAITING_RESPONSE)
                val response = receive(connection, cipher, progress) ?: return ReaderResult(ReaderVerdict.DECLINED, emptyList())
                progress(ReaderProgress.VERIFYING)
                return verifyReaderResponse(response, documents, transcript, key, anchors, policies) {
                    progress(ReaderProgress.CHECKING_STATUS)
                }
            } finally {
                withContext(NonCancellable) { cipher.close() }
            }
        } finally {
            withContext(NonCancellable) {
                try { ephemeral?.capabilities?.deleter?.delete() } finally { runtime.close() }
            }
        }
    }

    private suspend fun receive(
        connection: ProximityConnection,
        cipher: MdocSessionCipher,
        progress: (ReaderProgress) -> Unit,
    ): DeviceResponse? {
        val bytes = when (connection) {
            is ReaderResponseConnection -> connection.receiveResponse { progress(ReaderProgress.RECEIVING_RESPONSE) }
            else -> connection.receive()
        } ?: throw ProximityException(
            ProximityError.Transport("peer_disconnected", "Holder disconnected before sending a response"),
        )
        progress(ReaderProgress.DECODING_RESPONSE)
        var terminate = true
        var status = SessionStatusCode.CBOR_DECODING_ERROR
        try {
            val message = wire(ReaderProtocolIssue.ENVELOPE) {
                limits.requireSessionMessage(bytes)
                decode<SessionData>(bytes.toByteArray()).also { require(it.seq == null) }
            }
            if (message.status != null) {
                terminate = false
                if (message.statusCode != SessionStatusCode.SESSION_TERMINATION) {
                    throw ReaderProtocolException(ReaderProtocolIssue.PEER_STATUS)
                }
            }
            val encrypted = message.data ?: return null
            status = SessionStatusCode.SESSION_ENCRYPTION_ERROR
            val plaintext = wire(ReaderProtocolIssue.AUTHENTICATION) { cipher.decrypt(encrypted) }
            status = SessionStatusCode.CBOR_DECODING_ERROR
            val response = wire(ReaderProtocolIssue.DEVICE_RESPONSE) {
                limits.requireResponse(ByteString(plaintext))
                decode<DeviceResponse>(plaintext).also {
                    require(it.documents.orEmpty().size + it.documentErrors.orEmpty().size <= limits.maximumDocuments)
                    it.documents.orEmpty().forEach { document ->
                        val issuer = document.issuerSigned.namespaces.orEmpty()
                        val device = document.deviceSigned?.namespaces?.value?.entries.orEmpty()
                        require((issuer.keys + device.keys).size <= limits.maximumNamespacesPerDocument)
                        require(issuer.values.all { fields -> fields.entries.size <= limits.maximumElementsPerNamespace })
                        require(device.values.all { fields -> fields.entries.size <= limits.maximumElementsPerNamespace })
                    }
                    require(it.zkDocuments == null && it.encryptedDocuments == null)
                }
            }
            status = SessionStatusCode.SESSION_TERMINATION
            if (response.status != 0u) throw ReaderResponseException(response.status)
            return response
        } finally {
            if (terminate) {
                val reply = ByteString(coseCompliantCbor.encodeToByteArray(SessionData(status = status.code)))
                try {
                    withTimeout(timeouts.gracefulTermination) { connection.send(reply) }
                } catch (failure: Exception) {
                    if (status != SessionStatusCode.SESSION_TERMINATION) throw failure
                    if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                    // Status 20 is best effort once the response is decoded. A local write
                    // timeout can be ignored only while the enclosing session is active.
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }

    private inline fun <reified T> decode(bytes: ByteArray): T {
        MdocCborGuard.validate(bytes, limits.maximumCborDepth, limits.maximumCborItems, includeEmbeddedCbor = true)
        return coseCompliantCbor.decodeFromByteArray(bytes)
    }

    private inline fun <T> wire(issue: ReaderProtocolIssue, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw ReaderProtocolException(issue, failure)
    }
}
