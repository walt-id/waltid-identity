@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.verification

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.toCoseKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.issuance.MdlAge
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.document.IssuerSigned
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlinx.serialization.ExperimentalSerializationApi

class IssuerAuthenticationMsoSignedTimeTest {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
    private val notBefore = Instant.parse("2026-09-10T00:00:00Z")
    private val notAfter = Instant.parse("2026-09-20T00:00:00Z")

    @Test
    fun `accepts MSO signed at both certificate boundaries`() = runTest {
        verifyAt(notBefore)
        verifyAt(notAfter)
    }

    @Test
    fun `rejects MSO signed before certificate notBefore`() = runTest {
        val error = assertFailsWith<IllegalArgumentException> {
            verifyAt(Instant.parse("2026-09-09T23:59:59Z"))
        }
        assertTrue(error.message!!.contains("notBefore"))
    }

    @Test
    fun `rejects MSO signed after certificate notAfter`() = runTest {
        val error = assertFailsWith<IllegalArgumentException> {
            verifyAt(Instant.parse("2026-09-20T00:00:01Z"))
        }
        assertTrue(error.message!!.contains("notAfter"))
    }

    @Test
    fun `direct issuance enforces leaf validity using the recorded whole-second timestamp`() = runTest {
        for (time in listOf(notBefore, Instant.parse("2026-09-20T00:00:00.999Z"))) {
            val issued = issueAt(time)
            assertEquals(Instant.fromEpochSeconds(time.epochSeconds), issued.decodeMobileSecurityObject().validityInfo.signed)
        }
        for ((time, boundary) in listOf(
            Instant.parse("2026-09-09T23:59:59.999Z") to "notBefore",
            Instant.parse("2026-09-20T00:00:01Z") to "notAfter",
        )) {
            val error = assertFailsWith<IllegalArgumentException> { issueAt(time) }
            assertTrue(error.message.orEmpty().contains(boundary))
        }
    }

    @Test
    fun `direct ISO mDL issuance requires a document signer certificate`() = runTest {
        val error = assertFailsWith<IllegalArgumentException> { issueAt(notBefore, includeCertificate = false) }
        assertEquals("Cannot issue ISO mDL: a document signer certificate is required", error.message)
    }

    private suspend fun verifyAt(signedAt: Instant) {
        val issued = issueAt(signedAt, forVerification = true)
        verifyIssuerAuthentication(
            document = Document(docType = MdlAge.DOC_TYPE, issuerSigned = issued),
            validateCertificateConstraints = false,
        )
    }

    private suspend fun issueAt(
        signedAt: Instant,
        forVerification: Boolean = false,
        includeCertificate: Boolean = true,
    ): IssuerSigned {
        val issuerKey = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("issuer-auth-$signedAt"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val holderKey = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("holder-auth-$signedAt"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.KEY_AGREEMENT),
            )
        )
        val holderCoseKey = (holderKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey()
        suspend fun certificate(from: Instant, to: Instant) = X509CertificateUtil.createSelfSignedCertificate(
            issuerKey,
            SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER),
        ) {
            subjectDn = "CN=issuer-auth"
            validity = X509Certificate.Validity(from, to)
        }.let { CoseCertificate(it.encodedDer.toByteArray()) }

        val leaf = certificate(notBefore, notAfter)
        // Use the same signing key and replace the unprotected chain to test the verifier independently.
        val issuingLeaf = if (forVerification) certificate(notBefore - 1.days, notAfter + 1.days) else leaf
        val issued = MdocIssuer.issueUniversal(
            issuerKey = issuerKey,
            signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = if (includeCertificate) listOf(issuingLeaf) else emptyList(),
            holderKey = holderCoseKey,
            docType = MdlAge.DOC_TYPE,
            data = MdocIssuer.MdocUniversalIssuanceData(
                mapOf(MdlAge.NAMESPACE to JsonObject(mapOf("given_name" to JsonPrimitive("Jane"))))
            ),
            signedAt = signedAt,
            validFrom = signedAt,
            validUntil = signedAt + 365.days,
        )
        if (!forVerification) return issued
        val issuerAuth = issued.issuerAuth
        return IssuerSigned.fromIssuerSignedLists(
            namespaces = requireNotNull(issued.namespaces),
            issuerAuth = issuerAuth.copy(unprotected = issuerAuth.unprotected.copy(x5chain = listOf(leaf))),
        )
    }
}
