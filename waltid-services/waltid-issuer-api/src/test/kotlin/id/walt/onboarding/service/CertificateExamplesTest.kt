package id.walt.onboarding.service

import com.nimbusds.jose.jwk.ECKey
import id.walt.issuer.issuance.openapi.issuerapi.IssuanceExamples
import id.walt.issuer.issuance.openapi.issuerapi.MdocDocs
import id.walt.issuer.services.onboarding.OnboardingService
import id.walt.issuer.web.controllers.onboarding.openapi.DocumentSignerDocs
import id.walt.issuer.web.controllers.onboarding.openapi.IACADocs
import id.walt.x509.CertificateDer
import id.walt.x509.iso.documentsigner.parser.DocumentSignerCertificateParser
import id.walt.x509.iso.documentsigner.validate.DocumentSignerValidator
import id.walt.x509.iso.iaca.parser.IACACertificateParser
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.toKotlinInstant

class CertificateExamplesTest {
    private fun certificate(pem: String) =
        CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()) as X509Certificate

    @Test
    fun onboardingExamplesDescribeTheChainAndCanIssueAnotherSigner() = runTest {
        val root = IACADocs.response
        val signer = DocumentSignerDocs.response
        val ca = certificate(root.certificatePEM)
        val leaf = certificate(signer.certificatePEM)
        leaf.verify(ca.publicKey)
        assertEquals(ca.notBefore.toInstant().toKotlinInstant(), root.certificateData.notBefore)
        assertEquals(ca.notAfter.toInstant().toKotlinInstant(), root.certificateData.notAfter)
        assertEquals(leaf.notBefore.toInstant().toKotlinInstant(), signer.certificateData.notBefore)
        assertEquals(leaf.notAfter.toInstant().toKotlinInstant(), signer.certificateData.notAfter)
        assertEquals(leaf.publicKey, ECKey.parse(signer.documentSignerKey.jsonObject.getValue("jwk").toString()).toECPublicKey())

        val issued = OnboardingService.onboardDocumentSigner(DocumentSignerDocs.localRequest)
        certificate(issued.certificatePEM).verify(ca.publicKey)
    }

    @Test
    fun allFieldsExampleIssuesAValidGreekDocumentSigner() = runTest {
        val request = DocumentSignerDocs.allFieldsRequest
        val issued = OnboardingService.onboardDocumentSigner(request)
        val signer = DocumentSignerCertificateParser().parse(CertificateDer(certificate(issued.certificatePEM).encoded))
        val issuer = IACACertificateParser().parse(CertificateDer(certificate(request.iacaSigner.iacaPem).encoded))

        assertEquals("GR", signer.principalName.country)
        assertEquals("Αττική", signer.principalName.stateOrProvinceName)
        DocumentSignerValidator().validate(signer, issuer)
        assertEquals(issuer.issuerAlternativeName, signer.issuerAlternativeName)
    }

    @Test
    fun mdocUsesTheDocumentSigner() {
        val request = MdocDocs.mdlBaseIssuanceExample
        val leaf = certificate(requireNotNull(request.x5Chain).single())
        leaf.verify(certificate(MdocDocs.exampleRoot).publicKey)
        assertTrue("1.0.18013.5.1.2" in leaf.extendedKeyUsage)
        assertEquals(leaf.publicKey, ECKey.parse(request.issuerKey.getValue("jwk").toString()).toECPublicKey())
    }

    @Test
    fun sdJwtDidUsesTheCertifiedKeyWithoutTheMdocRestriction() {
        val leaf = certificate(IssuanceExamples.ISSUER_CERT)
        leaf.verify(certificate(IssuanceExamples.ROOT_CA_CERT).publicKey)
        assertTrue(leaf.keyUsage[0])
        assertNull(leaf.extendedKeyUsage)
        val encoded = IssuanceExamples.ISSUER_DID.removePrefix("did:jwk:")
        val didKey = ECKey.parse(Base64.getUrlDecoder().decode(encoded).decodeToString())
        assertFalse(didKey.isPrivate)
        assertEquals(leaf.publicKey, didKey.toECPublicKey())
    }
}
