@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.verification

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension
import id.walt.certificate.x509.extension.CrlDistributionPointsExtension.Companion.extensionCrlDistributionPoints
import id.walt.certificate.x509.model.GeneralName
import id.walt.certificate.x509.profile.IsoDocumentSignerX509CertificateProfile.profileDocumentSignerCertificate
import kotlinx.io.bytestring.ByteString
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
        for (time in listOf(notBefore, Instant.parse("2026-09-19T23:59:59.999Z"))) {
            val issued = issueAt(time)
            assertEquals(Instant.fromEpochSeconds(time.epochSeconds), issued.decodeMobileSecurityObject().validityInfo.signed)
        }
        for ((time, boundary) in listOf(
            Instant.parse("2026-09-09T23:59:59.999Z") to "notBefore",
            notAfter to "validUntil",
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

    @Test
    fun `sandbox exception requires the exact leaf and both PID types and retains expiry checks`() = runTest {
        val pid = "eu.europa.ec.eudi.pid.1"
        val signed = issueAt(notBefore, docType = pid, sandboxLeaf = true)
        val document = Document(docType = pid, issuerSigned = signed)
        val pin = signed.signerPin()
        val strict = assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(document, notBefore) }
        assertTrue("2.5.29.37" in strict.message.orEmpty())
        verifyIssuerAuthentication(document, notBefore, pin)
        assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(document, notBefore, SandboxPidSigner("00".repeat(32))) }
        assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(document.copy(docType = MdlAge.DOC_TYPE), notBefore, pin) }
        val expired = assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(document, notAfter + 1.days, pin) }
        assertTrue("expired" in expired.message.orEmpty())
    }

    @Test
    fun `relabelling a signed mDL as PID cannot use the sandbox pin`() = runTest {
        val signed = issueAt(notBefore, sandboxLeaf = true)
        val pin = signed.signerPin()
        val document = Document(docType = "eu.europa.ec.eudi.pid.1", issuerSigned = signed)
        val error = assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(document, notBefore, pin) }
        assertTrue("2.5.29.37" in error.message.orEmpty())
    }

    private fun IssuerSigned.signerPin(): SandboxPidSigner {
        val der = requireNotNull(issuerAuth.unprotected.x5chain).single().rawBytes
        return SandboxPidSigner(X509CertificateUtil.parseCertificateDerEncoded(ByteString(der)).fingerprintSha256Hex)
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
        docType: String = MdlAge.DOC_TYPE,
        sandboxLeaf: Boolean = false,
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
            if (sandboxLeaf) {
                subjectDn = "C=DE,O=Example,CN=Test PID signer"
                profileDocumentSignerCertificate()
                extensionCrlDistributionPoints {
                    addDistributionPointFullName(listOf(GeneralName(GeneralName.NameType.uniformResourceIdentifier, "https://example.org/test.crl")))
                }
                extensionBasicConstraints { cA = false }
                extensions.remove(ExtendedKeyUsageExtension.OID)
            }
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
            docType = docType,
            data = MdocIssuer.MdocUniversalIssuanceData(
                mapOf((if (docType == MdlAge.DOC_TYPE) MdlAge.NAMESPACE else docType) to JsonObject(mapOf("given_name" to JsonPrimitive("Jane"))))
            ),
            signedAt = signedAt,
            validFrom = signedAt,
        )
        if (!forVerification) return issued
        val issuerAuth = issued.issuerAuth
        return IssuerSigned.fromIssuerSignedLists(
            namespaces = requireNotNull(issued.namespaces),
            issuerAuth = issuerAuth.copy(unprotected = issuerAuth.unprotected.copy(x5chain = listOf(leaf))),
        )
    }
}
