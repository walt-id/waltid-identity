@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.cose.verifyDetached
import id.walt.crypto2.CryptoRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.io.bytestring.ByteString
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.edition2.deviceretrieval.*
import kotlinx.serialization.encodeToByteArray

data class ReaderDocumentRequest(val docType: String, val elements: List<ReaderElementRequest>)
data class ReaderElementRequest(
    val namespace: String,
    val name: String,
    val required: Boolean = true,
    val intentToRetain: Boolean = false,
)

/** Leaf-first DER chain. Sign the supplied COSE Sig_structure using ES256 and return raw r || s. */
class ReaderIdentity(chain: List<ByteArray>, internal val sign: suspend (ByteArray) -> ByteArray) {
    internal val certificates: List<CoseCertificate>
    internal val leaf: id.walt.certificate.x509.X509Certificate
    init {
        val limits = MdocProximityLimits()
        require(chain.size in 1..limits.maximumReaderCertificateChainLength)
        require(chain.all { it.isNotEmpty() } && chain.sumOf { it.size.toLong() } <= limits.maximumReaderCertificateBytes)
        certificates = chain.map { CoseCertificate(it.copyOf()) }
        leaf = certificates.map { parseReaderCertificate(it.rawBytes) }.first()
    }
}

enum class ReaderProgress {
    SENDING_REQUEST, AWAITING_RESPONSE, RECEIVING_RESPONSE, DECODING_RESPONSE, VERIFYING, CHECKING_STATUS, CLOSING,
}

/** A bearer that can signal the first incoming fragment before the complete message is available. */
interface ReaderResponseConnection : ProximityConnection {
    suspend fun receiveResponse(onFirstFragment: () -> Unit): ByteString?
}

/** [INDETERMINATE] means an enabled policy could not reach a decision, so the presentation is not accepted. */
enum class ReaderVerdict { VERIFIED, UNTRUSTED, INVALID, INCOMPLETE, DECLINED, INDETERMINATE }

/** Verification against caller-supplied roots. [policies] covers each presented document, including rejected ones. */
data class ReaderResult(
    val verdict: ReaderVerdict,
    val documents: List<ReaderDocumentResult>,
    val failedCheck: String? = null,
    val policies: List<ReaderPolicyResult> = emptyList(),
) {
    /** True only when the issuer's status information was read for every presented document. */
    val revocationChecked: Boolean get() = policies.filter { it.policy == ReaderPolicies.CREDENTIAL_STATUS }.let { checks ->
        checks.isNotEmpty() && checks.all { it.outcome == ReaderPolicyOutcome.PASSED || it.outcome == ReaderPolicyOutcome.FAILED }
    }
}

data class ReaderDocumentResult(
    val docType: String,
    val trusted: Boolean,
    val authentication: String,
    val elements: List<ReaderElementResult>,
)

class ReaderElementResult internal constructor(
    val namespace: String,
    val name: String,
    val source: String,
    valueCbor: ByteArray?,
    val signedName: String? = name.takeIf { valueCbor != null },
    val ageOver: Boolean? = null,
) {
    private val encoded = valueCbor?.let { ByteString(it) }
    val valueCbor: ByteArray? get() = encoded?.toByteArray()
}

class ReaderSigningException internal constructor(cause: Throwable) : Exception("Reader authentication failed", cause)

/** A decoded DeviceResponse reporting an ISO general, CBOR decoding or CBOR validation error. */
class ReaderResponseException internal constructor(val status: UInt) : Exception("Holder returned DeviceResponse status $status")

/** Fixed local categories. Peer data and native decoder errors must never be shown to the user. */
enum class ReaderProtocolIssue {
    ENGAGEMENT, SESSION_KEY, ENVELOPE, PEER_STATUS, AUTHENTICATION, DEVICE_RESPONSE,
}

class ReaderProtocolException(val issue: ReaderProtocolIssue, cause: Throwable? = null) : Exception(issue.name, cause)

internal const val MDL_TYPE = "org.iso.18013.5.1.mDL"
internal const val MDL_NAMESPACE = "org.iso.18013.5.1"

internal fun mdlAgeThreshold(namespace: String, name: String): Int? = name
    .takeIf { namespace == MDL_NAMESPACE && it.startsWith("age_over_") }
    ?.removePrefix("age_over_")?.takeIf { it.length == 2 && it.all { digit -> digit in '0'..'9' } }?.toInt()

internal fun List<ReaderDocumentRequest>.snapshotRequests(limits: MdocProximityLimits): List<ReaderDocumentRequest> {
    require(size in 1..limits.maximumDocuments && distinctBy { it.docType }.size == size)
    return map { document ->
        require(document.docType.isNotBlank() && document.elements.isNotEmpty())
        if (document.docType == MDL_TYPE) {
            require(document.elements.count { mdlAgeThreshold(it.namespace, it.name) != null } <= 2) {
                "An mDL exchange permits at most two age attestations"
            }
        }
        val groups = document.elements.groupBy { it.namespace }
        require(groups.size <= limits.maximumNamespacesPerDocument)
        groups.forEach { (namespace, fields) ->
            require(namespace.isNotBlank() && fields.all { it.name.isNotBlank() })
            require(fields.size <= limits.maximumElementsPerNamespace && fields.distinctBy { it.name }.size == fields.size)
        }
        document.copy(elements = document.elements.toList())
    }
}

internal suspend fun buildReaderRequest(
    documents: List<ReaderDocumentRequest>,
    transcript: SessionTranscript,
    identity: ReaderIdentity?,
    runtime: CryptoRuntime,
): ByteArray {
    val requests = documents.map { document ->
        val items = ItemsRequest(document.docType, document.elements.groupBy { it.namespace }.mapValues { (_, fields) ->
            ItemsRequestList(fields.map { ItemRequest(it.name, it.intentToRetain) })
        })
        val exact = ByteStringWrapper(items, coseCompliantCbor.encodeToByteArray(items))
        val authentication = identity?.authenticate(ReaderAuthenticationPayloads.forDocument(transcript, exact), runtime)
        DocRequest(exact, authentication)
    }
    return coseCompliantCbor.encodeToByteArray(DeviceRequest(version = DeviceRequest.VERSION, docRequests = requests))
}

private suspend fun ReaderIdentity.authenticate(payload: ByteArray, runtime: CryptoRuntime): CoseSign1 = try {
    val publicKey = leaf.restoreSubjectPublicKey(runtime)
    val proof = CoseSign1.createAndSignDetached(
        protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256),
        unprotectedHeaders = CoseHeaders(x5chain = certificates),
        detachedPayload = payload,
        signer = { bytes -> sign(bytes).also { require(it.size == 64) } },
    )
    require(proof.verifyDetached(key = publicKey, detachedPayload = payload, allowedAlgorithms = setOf(Cose.Algorithm.ES256)))
    proof
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Throwable) {
    if (failure is Error) throw failure
    throw ReaderSigningException(failure)
}

internal fun parseReaderCertificate(bytes: ByteArray) = try {
    X509CertificateUtil.parseCertificateDerEncoded(ByteString(bytes))
} catch (failure: Throwable) {
    if (failure is Error || failure is CancellationException) throw failure
    throw IllegalArgumentException("Invalid DER certificate", failure)
}
