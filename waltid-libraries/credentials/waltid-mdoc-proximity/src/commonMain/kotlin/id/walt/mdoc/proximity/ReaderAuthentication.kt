@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity

import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.cose.verifyDetached
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.ReaderAuthenticationPayloads
import kotlinx.io.bytestring.ByteString
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import id.walt.mdoc.readertrust.ReaderAuthenticationEvidence
import id.walt.mdoc.readertrust.ReaderAuthenticationScope
import id.walt.mdoc.readertrust.ReaderTrustDecision
import id.walt.mdoc.readertrust.ReaderTrustEvaluator
import id.walt.mdoc.readertrust.ReaderTrustState

/** Only cryptographically valid statements can carry evidence and an application trust decision. */
sealed interface ReaderAuthenticationResult {
    /** No statement was supplied for this scope. */
    data object Absent : ReaderAuthenticationResult

    /**
     * The statement structure or certificate limits prevented verification. Reject disclosure.
     *
     * @constructor Explain why the statement could not be processed without exposing raw input.
     */
    data class Malformed(
        /** Diagnostic for this statement. Do not expose raw messages in support logs. */
        val reason: String,
    ) : ReaderAuthenticationResult
    /**
     * The signature or its verification material failed cryptographic verification. Reject disclosure.
     *
     * @constructor Supply a diagnostic for a failed signature check.
     */
    data class Invalid(
        /** Diagnostic for this statement. Do not expose raw messages in support logs. */
        val reason: String,
    ) : ReaderAuthenticationResult
    /**
     * The request signature verified for this scope. Check the independent policy decision before consent.
     *
     * @constructor Pair the exact verified evidence with the decision for that statement.
     */
    data class Valid(
        /** The original certificate chain and the scope bound to the verified signature. */
        val evidence: ReaderAuthenticationEvidence,
        /** Policy decision for this verified statement, including the possibility of no trust. */
        val trust: ReaderTrustDecision,
    ) : ReaderAuthenticationResult
}

/**
 * Signature and trust results for the original scopes of one request.
 *
 * @constructor Copies both lists. Supply one result per requested document in original order.
 */
class DeviceRequestReaderAuthentication(
    documents: List<ReaderAuthenticationResult>,
    wholeRequest: List<ReaderAuthenticationResult>,
) {
    private val documentResults = documents.toList()
    private val wholeRequestResults = wholeRequest.toList()

    /** Detached entries in document request order, including absent signatures. */
    val documents: List<ReaderAuthenticationResult> get() = documentResults.toList()
    /** Detached whole-request entries in statement order. Empty if no such statement was supplied. */
    val wholeRequest: List<ReaderAuthenticationResult> get() = wholeRequestResults.toList()
}

/** Signature verification alone, independent of certificate trust. */
enum class ReaderAuthenticationDisplayValidity {
    /** No statement in this scope. */
    ABSENT,
    /** Unusable structure or limit exceeded. */
    MALFORMED,
    /** Cryptographic verification failed. */
    INVALID,
    /** Signature verified. Inspect trust separately. */
    VALID,
}

/**
 * Scoped display facts without raw evidence. Sanitize any custom labels and reasons before display.
 *
 * @constructor Use a nonnegative statement index. Supply trust only for a valid signature and omit blank
 * labels or reasons.
 */
data class ReaderAuthenticationDisplayEntry(
    /** Part of the request covered by this statement. */
    val scope: ReaderAuthenticationScope,
    /** Nonnegative, zero-based statement position within this scope. */
    val authenticationIndex: Int,
    /** Signature result for this scope. */
    val validity: ReaderAuthenticationDisplayValidity,
    /** Policy outcome. Must be unevaluated unless the signature verified. */
    val trust: ReaderTrustState,
    /** Optional nonblank reader label. Use it as identity only for trusted evidence. */
    val displayName: String? = null,
    /** Diagnostic for this statement. Do not expose raw messages in support logs. */
    val reason: String? = null,
) {
    init {
        require(authenticationIndex >= 0)
        require(validity == ReaderAuthenticationDisplayValidity.VALID || trust == ReaderTrustState.NOT_EVALUATED)
        require(displayName == null || displayName.isNotBlank())
        require(reason == null || reason.isNotBlank())
    }
}

/**
 * Copies display entries for one request. Preserve scopes and distinct signers when presenting consent.
 *
 * @constructor Preserve the original scopes and ordering when supplying these two lists.
 */
class DeviceRequestReaderAuthenticationDisplay(
    documents: List<ReaderAuthenticationDisplayEntry>,
    wholeRequest: List<ReaderAuthenticationDisplayEntry>,
) {
    private val documentEntries = documents.toList()
    private val wholeRequestEntries = wholeRequest.toList()

    /** Detached entries in document request order, including absent signatures. */
    val documents: List<ReaderAuthenticationDisplayEntry> get() = documentEntries.toList()
    /** Detached whole-request entries in statement order. Empty if no such statement was supplied. */
    val wholeRequest: List<ReaderAuthenticationDisplayEntry> get() = wholeRequestEntries.toList()
}

/**
 * Drops raw certificates and signatures. Retain original evidence privately if distinct signing keys must be
 * compared.
 */
fun DeviceRequestReaderAuthentication.toDisplaySafe(): DeviceRequestReaderAuthenticationDisplay =
    DeviceRequestReaderAuthenticationDisplay(
        documents = documents.mapIndexed { index, result ->
            result.toDisplayEntry(ReaderAuthenticationScope.Document(index), 0)
        },
        wholeRequest = wholeRequest.mapIndexed { index, result ->
            result.toDisplayEntry(ReaderAuthenticationScope.WholeRequest, index)
        },
    )

private fun ReaderAuthenticationResult.toDisplayEntry(
    scope: ReaderAuthenticationScope,
    authenticationIndex: Int,
): ReaderAuthenticationDisplayEntry = ReaderAuthenticationDisplayEntry(
    scope = scope,
    authenticationIndex = authenticationIndex,
    validity = when (this) {
        ReaderAuthenticationResult.Absent -> ReaderAuthenticationDisplayValidity.ABSENT
        is ReaderAuthenticationResult.Malformed -> ReaderAuthenticationDisplayValidity.MALFORMED
        is ReaderAuthenticationResult.Invalid -> ReaderAuthenticationDisplayValidity.INVALID
        is ReaderAuthenticationResult.Valid -> ReaderAuthenticationDisplayValidity.VALID
    },
    trust = (this as? ReaderAuthenticationResult.Valid)?.trust?.state ?: ReaderTrustState.NOT_EVALUATED,
    displayName = (this as? ReaderAuthenticationResult.Valid)?.trust?.displayName,
    reason = when (this) {
        is ReaderAuthenticationResult.Malformed -> reason
        is ReaderAuthenticationResult.Invalid -> reason
        is ReaderAuthenticationResult.Valid -> trust.reason
        ReaderAuthenticationResult.Absent -> null
    },
)

/**
 * Verifies detached document and whole-request signatures with the exact session transcript.
 *
 * @constructor Supply the host trust evaluator, a nonempty set of permitted COSE algorithms and per-statement
 * certificate limits. The host owns consent and disclosure policy.
 */
class ReaderAuthenticationVerifier(
    private val trustEvaluator: ReaderTrustEvaluator,
    allowedAlgorithms: Set<Int>,
    private val limits: MdocProximityLimits = MdocProximityLimits(),
) {
    private val allowedAlgorithms = allowedAlgorithms.toSet()
    private val cryptoRuntime = CryptoRuntime(defaultSoftwareKeyProviders())

    init {
        require(this.allowedAlgorithms.isNotEmpty()) { "At least one reader-authentication algorithm is required" }
    }

    /**
     * Checks each supplied statement against `request` and `transcript`. Only verified statements reach
     * policy callbacks, which may perform I/O before consent. Ordinary policy exceptions produce untrusted
     * decisions. Cancellation propagates. Reject malformed, invalid or revoked results before considering
     * trusted coverage.
     */
    suspend fun verify(
        request: DeviceRequest,
        transcript: SessionTranscript,
    ): DeviceRequestReaderAuthentication {
        val documents = request.docRequests.mapIndexed { index, docRequest ->
            docRequest.readerAuth?.let { signature ->
                verifyOne(
                    signature,
                    ReaderAuthenticationPayloads.forDocument(transcript, docRequest.itemsRequest),
                    ReaderAuthenticationEvidence(
                        scope = ReaderAuthenticationScope.Document(index),
                    ),
                )
            } ?: ReaderAuthenticationResult.Absent
        }
        val whole = request.readerAuthAll.orEmpty().mapIndexed { index, signature ->
            verifyOne(
                signature,
                ReaderAuthenticationPayloads.forAllDocuments(
                    transcript,
                    request.docRequests.map { it.itemsRequest },
                    request.deviceRequestInfo,
                ),
                ReaderAuthenticationEvidence(
                    scope = ReaderAuthenticationScope.WholeRequest,
                    authenticationIndex = index,
                ),
            )
        }
        return DeviceRequestReaderAuthentication(documents, whole)
    }

    private suspend fun verifyOne(
        signature: CoseSign1,
        detachedPayload: ByteArray,
        evidence: ReaderAuthenticationEvidence,
    ): ReaderAuthenticationResult {
        val chain = try {
            certificateChain(signature)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: Exception) {
            return ReaderAuthenticationResult.Malformed(cause.message ?: "Malformed reader authentication")
        }
        val chainBytes = chain.sumOf { it.size.toLong() }
        if (
            chain.size > limits.maximumReaderCertificateChainLength ||
            chainBytes > limits.maximumReaderCertificateBytes.toLong()
        ) {
            return ReaderAuthenticationResult.Malformed("Reader certificate chain exceeds configured limits")
        }
        val valid = try {
            val certificates = chain.map { X509CertificateUtil.parseCertificateDerEncoded(ByteString(it)) }
            // Authentication validity proves the request signature with the leaf key. Certification-path,
            // revocation, ecosystem roots, and authorization remain exclusively trust-evaluator concerns.
            signature.verifyDetached(
                key = certificates.first().restoreSubjectPublicKey(cryptoRuntime),
                detachedPayload = detachedPayload,
                allowedAlgorithms = allowedAlgorithms,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Native ASN.1 structural failures inherit Throwable directly. Untrusted certificate
            // decoding must still become invalid authentication; cancellation is rethrown above.
            false
        }
        if (!valid) return ReaderAuthenticationResult.Invalid("Reader authentication signature is invalid")
        val verifiedEvidence = ReaderAuthenticationEvidence(evidence.scope, evidence.authenticationIndex, chain.map { ByteString(it) })
        val trust = try {
            trustEvaluator.evaluate(verifiedEvidence)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ReaderTrustDecision(ReaderTrustState.VALID_BUT_UNTRUSTED, "Reader trust evaluation is unavailable")
        }
        return ReaderAuthenticationResult.Valid(verifiedEvidence, trust)
    }

    private fun certificateChain(signature: CoseSign1): List<ByteArray> {
        require(signature.payload == null) { "Reader authentication must use a detached payload" }
        val protected = if (signature.protected.isEmpty()) CoseHeaders()
            else coseCompliantCbor.decodeFromByteArray(CoseHeaders.serializer(), signature.protected)
        val protectedChain = protected.x5chain
        val unprotectedChain = signature.unprotected.x5chain
        require(protectedChain == null || unprotectedChain == null) {
            "Reader authentication x5chain cannot appear in both protected and unprotected headers"
        }
        val chain = unprotectedChain ?: protectedChain
            ?: throw IllegalArgumentException("Reader authentication has no x5chain")
        require(chain.isNotEmpty()) { "Reader authentication x5chain is empty" }
        return chain.map { it.rawBytes.copyOf() }
    }
}
