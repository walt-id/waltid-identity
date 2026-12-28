@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.verifier.mobile

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.cose.*
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.mdoc.proximity.*
import id.walt.policies2.vc.policies.status.model.IETFStatusContent
import id.walt.statuslist.codec.TokenStatusListCodec
import id.walt.statuslist.model.IndexedStatus
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.CborLabel
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

class CredentialStatusPolicyTest {
    private val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
    private val uri = "https://status.example/list"

    @Serializable
    private data class Token(
        @CborLabel(2) val sub: String,
        @CborLabel(4) val exp: Long,
        @CborLabel(6) val iat: Long,
        @CborLabel(65533) val statusList: IETFStatusContent,
    )

    private class Issuer(
        val ca: X509Certificate, val signerKey: Key, val signer: X509Certificate,
        val statusKey: Key, val statusSigner: X509Certificate,
    )

    private fun check(block: suspend (CryptoRuntime) -> Unit) = runTest {
        withContext(Dispatchers.Default) {
            val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
            try { block(runtime) } finally { runtime.close() }
        }
    }

    private suspend fun CryptoRuntime.issuer(name: String): Issuer {
        suspend fun key(id: String) = generateSoftwareKey(GenerateSoftwareKeyRequest(
            KeyId("$name-$id"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        ))
        val caKey = key("ca")
        val ca = X509CertificateUtil.createSelfSignedCertificate(caKey, algorithm) {
            subjectDn = "CN=Test IACA"; extensionBasicConstraints { cA = true }
        }
        suspend fun issued(key: Key, cn: String) = X509CertificateUtil.createCertificate(caKey, ca, algorithm) {
            subjectDn = "CN=$cn"; subjectPublicKey(key)
        }
        val signer = key("signer")
        val status = key("status")
        return Issuer(ca, signer, issued(signer, "Signer"), status, issued(status, "Status signer"))
    }

    private fun X509Certificate.cose() = CoseCertificate(encodedDer.toByteArray())

    // The signer omits its CA, as ISO requires, so the policy must use the reader's configured root.
    private suspend fun Issuer.document(withStatus: Boolean = true): Document {
        val now = Clock.System.now()
        return Document(docType = "org.iso.18013.5.1.mDL", issuerSigned = MdocIssuer.issueUniversal(
            issuerKey = signerKey, signatureAlgorithm = Cose.Algorithm.ES256, issuerCertificate = listOf(signer.cose()),
            holderKey = (signerKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey(),
            docType = "org.iso.18013.5.1.mDL",
            data = MdocIssuer.MdocUniversalIssuanceData(mapOf("org.iso.18013.5.1" to buildJsonObject { put("family_name", "Example") })),
            validFrom = now, validUntil = now + 1.hours, signedAt = now,
            status = if (withStatus) Status(statusList = Status.StatusListInfo(0u, UniformResourceIdentifier(uri))) else null,
        ))
    }

    private suspend fun Issuer.statusList(value: UInt): ByteArray {
        val now = Clock.System.now()
        return CoseSign1.createAndSign(
            protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256,
                type = CoseContentType.AsString("application/statuslist+cwt"), x5chain = listOf(statusSigner.cose())),
            unprotectedHeaders = CoseHeaders(),
            payload = coseCompliantCbor.encodeToByteArray(Token(uri, (now + 1.hours).epochSeconds, now.epochSeconds,
                IETFStatusContent(1, TokenStatusListCodec.encode(listOf(IndexedStatus(0, value)), 1, 16)))),
            signer = statusKey.toCoseSigner(Cose.Algorithm.ES256),
        ).toTagged()
    }

    private var requests = 0

    private suspend fun Issuer.decide(
        body: ByteArray? = null, document: Document? = null, code: HttpStatusCode = HttpStatusCode.OK,
    ): ReaderDocumentPolicy.Decision {
        val client = HttpClient(MockEngine {
            requests++
            respond(body ?: byteArrayOf(), code, headersOf(HttpHeaders.ContentType, "application/statuslist+cwt"))
        })
        return try {
            CredentialStatusPolicy(client).verify(document ?: document(), ca)
        } finally {
            client.close()
        }
    }

    @Test
    fun clearStatusPassesUsingTheConfiguredRoot() = check { runtime ->
        val issuer = runtime.issuer("a")
        assertEquals(ReaderDocumentPolicy.Decision(ReaderPolicyOutcome.PASSED), issuer.decide(issuer.statusList(0u)))
        assertEquals(1, requests)
    }

    @Test
    fun revokedStatusFails() = check { runtime ->
        val issuer = runtime.issuer("a")
        assertEquals(ReaderDocumentPolicy.Decision(ReaderPolicyOutcome.FAILED, "revoked"), issuer.decide(issuer.statusList(1u)))
    }

    @Test
    fun serverErrorIsUnavailable() = check { runtime ->
        assertEquals(ReaderDocumentPolicy.Decision(ReaderPolicyOutcome.UNAVAILABLE, "network"),
            runtime.issuer("a").decide(code = HttpStatusCode.ServiceUnavailable))
    }

    @Test
    fun listSignedByAnotherAuthorityIsNotBelieved() = check { runtime ->
        val foreign = runtime.issuer("b").statusList(0u)
        assertEquals(ReaderPolicyOutcome.UNAVAILABLE, runtime.issuer("a").decide(foreign).outcome)
    }

    @Test
    fun documentWithoutStatusMakesNoRequest() = check { runtime ->
        val issuer = runtime.issuer("a")
        assertEquals(ReaderPolicyOutcome.NOT_APPLICABLE, issuer.decide(document = issuer.document(withStatus = false)).outcome)
        assertEquals(0, requests)
    }

    @Test
    fun resultsListEveryPolicyIncludingOnesTurnedOff() {
        val result = ReaderResult(ReaderVerdict.INDETERMINATE, emptyList(), policies = listOf(
            ReaderPolicyResult("doc", ReaderPolicies.CERTIFICATE_PROFILE, ReaderPolicyOutcome.SKIPPED, "disabled"),
            ReaderPolicyResult("doc", ReaderPolicies.CREDENTIAL_STATUS, ReaderPolicyOutcome.UNAVAILABLE, "network"),
        )).toMobile(setOf(VerificationPolicy.DOCUMENT_VALIDITY, VerificationPolicy.CREDENTIAL_STATUS))
        assertEquals(VerificationVerdict.INDETERMINATE, result.verdict)
        assertFalse(result.revocationChecked)
        assertEquals(listOf(
            PolicyResult("doc", VerificationPolicy.CERTIFICATE_PROFILE, PolicyOutcome.SKIPPED, "disabled"),
            PolicyResult("doc", VerificationPolicy.DOCUMENT_VALIDITY, PolicyOutcome.SKIPPED),
            PolicyResult("doc", VerificationPolicy.ISSUER_JURISDICTION, PolicyOutcome.SKIPPED, "disabled"),
            PolicyResult("doc", VerificationPolicy.CREDENTIAL_STATUS, PolicyOutcome.UNAVAILABLE, "network"),
        ), result.policies)
    }

    @Test
    fun revocationNeedsAnExplicitChoice() {
        assertFalse(VerificationPolicy.CREDENTIAL_STATUS in VerificationPolicy.defaults)
        assertEquals(3, VerificationPolicy.defaults.size)
    }
}
