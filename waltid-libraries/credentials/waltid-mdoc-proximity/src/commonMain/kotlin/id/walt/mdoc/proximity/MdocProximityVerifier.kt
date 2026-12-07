package id.walt.mdoc.proximity

import id.walt.mdoc.encoding.requireSupportedMdocVersion
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.cose.CoseKey
import id.walt.cose.coseCompliantCbor
import id.walt.mdoc.encoding.validateMdocCbor
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.engagement.DeviceEngagement
import id.walt.mdoc.verification.MdocVerifier
import id.walt.mdoc.verification.VerificationResult
import id.walt.mdoc.verification.verifyIssuerAuthentication
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray

/** Checks a decrypted response without owning the reader's session keys or retrieval channel. */
@OptIn(ExperimentalSerializationApi::class)
object MdocProximityVerifier {
    /**
     * Parsed reader input awaiting verification.
     *
     * @constructor Pair the decrypted response with the transcript of the same exchange.
     */
    data class Submission(
        /** Decoded DeviceResponse awaiting checks. */
        val response: DeviceResponse,
        /** Transcript reconstructed from the original engagement, reader key and handover. */
        val transcript: SessionTranscript,
    )

    /** Parse before creating a session. Preserve transcript inputs verbatim, including CBOR extensions. */
    fun parse(
        deviceResponse: ByteArray,
        deviceEngagement: ByteArray,
        eReaderKey: ByteArray,
        handover: MdocSessionHandover,
    ): Submission {
        coseCompliantCbor.decodeFromByteArray<DeviceEngagement>(deviceEngagement)
        val readerKey = coseCompliantCbor.decodeFromByteArray<CoseKey>(eReaderKey)
        require(readerKey.d == null) { "eReaderKey must contain public key material only" }
        validateMdocCbor(deviceResponse)
        val response = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(deviceResponse)
        requireSupportedMdocVersion(response.version)
        // Decode embedded signed structures now too: malformed CBOR must not create a session.
        response.documents.orEmpty().forEach { document ->
            document.issuerSigned.decodeMobileSecurityObject()
        }
        return Submission(response, handover.createTranscript(ByteString(deviceEngagement), ByteString(eReaderKey)))
    }

    /**
     * Checks ordinary documents, device proofs and supplied chain signatures. Rejects empty responses,
     * document errors and invalid proofs. Apply independent IACA or VICAL trust policy to the result.
     */
    suspend fun verify(submission: Submission): List<VerificationResult> {
        require(submission.response.status == 0u) { "DeviceResponse status is ${submission.response.status}" }
        require(submission.response.documentErrors.isNullOrEmpty()) { "DeviceResponse contains document errors" }
        val documents = submission.response.documents.orEmpty()
        require(documents.isNotEmpty()) { "DeviceResponse contains no documents" }
        return documents.map { document ->
            val result = MdocVerifier.verify(document, submission.transcript)
            require(result.valid) { result.errors.joinToString("; ") }
            require(document.docType == document.issuerSigned.decodeMobileSecurityObject().docType) {
                "Document docType differs from the signed MSO docType"
            }
            val certificates = verifyIssuerAuthentication(document).certificateChain
            // Check the supplied chain's signatures; IACA/VICAL policies establish external trust.
            val chain = X509CertificateUtil.validateCertificateChain(certificates, InMemoryTrustStore(certificates.takeLast(1)))
            require(chain.valid) { "Document signer certificate chain is invalid: ${chain.errorLog}" }
            result
        }
    }
}
