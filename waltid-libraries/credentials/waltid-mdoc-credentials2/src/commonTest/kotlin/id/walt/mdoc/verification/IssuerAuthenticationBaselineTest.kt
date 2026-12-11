package id.walt.mdoc.verification

import id.walt.certificate.x509.extension.AuthorityInfoAccessExtension
import id.walt.certificate.x509.extension.AuthorityInfoAccessExtension.Companion.extensionAuthorityInfoAccess
import id.walt.certificate.x509.extension.QcStatementsExtension.Companion.extensionQcStatements
import id.walt.certificate.x509.profile.EtsiPidProviderX509CertificateProfile
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension.Companion.extensionExtendedKeyUsage
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.certificate.x509.extension.KeyUsageExtension.KeyUsage
import id.walt.cose.CoseHeaders
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.mdoc.issuance.MdlAge
import id.walt.mdoc.testing.mdocCertificateFixture
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

class IssuerAuthenticationBaselineTest {
    @Test
    fun `signed standard PID namespace selects ETSI while custom namespaces do not`() = runTest {
        val standard = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID, namespace = "eu.europa.ec.eudi.pid.1")
        assertEquals(MdocCertificateProfile.ETSI_PID, verifyMdocCertificateProfile(standard.document))
        val invalid = mdocCertificateFixture(namespace = "eu.europa.ec.eudi.pid.1")
        verifyIssuerAuthentication(invalid.document)
        assertFailsWith<IllegalArgumentException> { verifyMdocCertificateProfile(invalid.document) }
        val custom = mdocCertificateFixture()
        assertNull(verifyMdocCertificateProfile(custom.document))
        assertFailsWith<IllegalArgumentException> {
            verifyMdocCertificateProfile(custom.document, MdocCertificateProfile.ETSI_PID)
        }
        val photoId = mdocCertificateFixture(docType = "org.iso.23220.photoid.1")
        assertNull(verifyMdocCertificateProfile(photoId.document))
    }

    @Test
    fun `ETSI signing usages A B C and F pass baseline and PID profile`() = runTest {
        val signing = setOf(KeyUsage.digitalSignature, KeyUsage.nonRepudiation)
        val permitted = listOf(setOf(KeyUsage.nonRepudiation), signing, setOf(KeyUsage.digitalSignature),
            signing + KeyUsage.keyEncipherment, signing + KeyUsage.keyAgreement)
        for (usage in permitted) {
            val fixture = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID) {
                extensionKeyUsage { critical = true; usage.forEach { addKeyUsage(it) } }
            }
            verifyIssuerAuthentication(fixture.document)
            verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ETSI_PID)
            assertFailsWith<IllegalArgumentException> {
                verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ISO_18013_5)
            }
        }
        val mixedMdl = mdocCertificateFixture(MdocCertificateProfile.ISO_18013_5, MdlAge.DOC_TYPE) {
            extensionKeyUsage { critical = true; signing.forEach { addKeyUsage(it) } }
        }
        verifyIssuerAuthentication(mixedMdl.document)
        assertFailsWith<IllegalArgumentException> { verifyMdocCertificateProfile(mixedMdl.document) }
        for (usage in listOf(setOf(KeyUsage.keyEncipherment), signing + KeyUsage.keyCertSign,
            setOf(KeyUsage.digitalSignature, KeyUsage.keyAgreement))) {
            val fixture = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID) {
                extensionKeyUsage { critical = true; usage.forEach { addKeyUsage(it) } }
            }
            assertFailsWith<IllegalArgumentException>("Unexpectedly accepted PID key usage: $usage") {
                verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ETSI_PID)
            }
        }
    }

    @Test
    fun `PID QcType does not require QcCompliance`() = runTest {
        val fixture = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID) {
            extensionQcStatements { addQcType(EtsiPidProviderX509CertificateProfile.QUALIFIED_CERTIFICATE_STATEMENT_ETSI_PID_PROVIDER) }
        }
        verifyIssuerAuthentication(fixture.document)
        verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ETSI_PID)
        val missing = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID) {
            extensionQcStatements { addQcCompliance() }
        }
        assertFailsWith<IllegalArgumentException> {
            verifyMdocCertificateProfile(missing.document, MdocCertificateProfile.ETSI_PID)
        }
    }

    @Test
    fun `CA issued PID requires HTTP or HTTPS caIssuers access`() = runTest {
        for (uri in listOf("http://example.com/ca", "HTTPS://[2001:db8::1]:8443/ca%20issuer")) {
            val fixture = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID) {
                extensionAuthorityInfoAccess { addCaIssuerUri(uri) }
            }
            verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ETSI_PID)
        }
        for (uri in listOf("ldap://example.com/ca", "https://", "https://ca.example/a b", "https://ca.example:65536/cert", "https://ca.example/%GG", "")) {
            val fixture = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID) {
                extensionAuthorityInfoAccess {
                    addCaIssuerUri(uri)
                    addOcspResponderUri("https://example.com/ocsp")
                }
            }
            assertFailsWith<IllegalArgumentException>("Unexpectedly accepted caIssuers URI: $uri") {
                verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ETSI_PID)
            }
        }
        val selfIssued = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID) {
            subjectDn = "CN=Profile Test IACA,O=Test,OrganizationIdentifier=VATAT-U99999999,C=AT"
            extensions.remove(AuthorityInfoAccessExtension.OID)
        }
        assertFailsWith<IllegalArgumentException> {
            verifyMdocCertificateProfile(selfIssued.document, MdocCertificateProfile.ETSI_PID)
        }
        val ocspOnly = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID) {
            extensionAuthorityInfoAccess { addOcspResponderUri("https://example.com/ocsp") }
        }
        assertFailsWith<IllegalArgumentException> {
            verifyMdocCertificateProfile(ocspOnly.document, MdocCertificateProfile.ETSI_PID)
        }
    }

    @Test
    fun `generic PID signatures pass independently of ISO profile restrictions`() = runTest {
        // Reproduces the recorded long-lived/no-EKU PID and non-critical-KU interop constraints.
        val fixture = mdocCertificateFixture()
        verifyIssuerAuthentication(fixture.document)
        assertNull(verifyMdocCertificateProfile(fixture.document))
        assertFailsWith<IllegalArgumentException> {
            verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ISO_18013_5)
        }
        assertFailsWith<IllegalArgumentException> {
            verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ETSI_PID)
        }
    }

    @Test
    fun `PID with noncritical EKU and without ISO distribution extensions passes baseline`() = runTest {
        // Reproduces the Dutch report's noncritical EKU and absent IAN/CDP, not its unavailable certificate.
        val fixture = mdocCertificateFixture {
            extensionExtendedKeyUsage { critical = false; addKeyUsage(ExtendedKeyUsageExtension.KeyUsage.mdlDS) }
        }
        verifyIssuerAuthentication(fixture.document)
        assertNull(verifyMdocCertificateProfile(fixture.document))
        assertFailsWith<IllegalArgumentException> {
            verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ISO_18013_5)
        }
    }

    @Test
    fun `ISO is automatic for signed mDL docType and cannot be bypassed by its outer type`() = runTest {
        val good = mdocCertificateFixture(MdocCertificateProfile.ISO_18013_5, MdlAge.DOC_TYPE)
        verifyIssuerAuthentication(good.document)
        assertEquals(MdocCertificateProfile.ISO_18013_5, verifyMdocCertificateProfile(good.document))
        val bad = mdocCertificateFixture(docType = MdlAge.DOC_TYPE)
        verifyIssuerAuthentication(bad.document)
        assertFailsWith<IllegalArgumentException> { verifyMdocCertificateProfile(bad.document) }
        val changedType = bad.document.copy(docType = "eu.europa.ec.eudi.pid.1")
        assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(changedType) }
        assertFailsWith<IllegalArgumentException> { verifyMdocCertificateProfile(changedType) }
    }

    @Test
    fun `ETSI PID is explicitly selectable and does not inherit the ISO lifetime or EKU requirements`() = runTest {
        val fixture = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID)
        verifyIssuerAuthentication(fixture.document)
        assertEquals(MdocCertificateProfile.ETSI_PID,
            verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ETSI_PID))
        assertFailsWith<IllegalArgumentException> {
            verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ISO_18013_5)
        }
    }

    @Test
    fun `signing key usage and certificate time remain baseline requirements`() = runTest {
        val wrongUsage = mdocCertificateFixture {
            extensionKeyUsage { addKeyUsage(KeyUsage.keyEncipherment) }
        }
        assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(wrongUsage.document) }
        val good = mdocCertificateFixture()
        assertFailsWith<IllegalArgumentException> {
            verifyIssuerAuthentication(good.document, verificationTime = Clock.System.now() + 800.days)
        }
        assertFailsWith<IllegalArgumentException> {
            verifyIssuerAuthentication(good.document, verificationTime = Clock.System.now() - 10.days)
        }
    }

    @Test
    fun `CA flagged signing leaves remain baseline-valid but fail the end-entity profile`() = runTest {
        val fixture = mdocCertificateFixture {
            extensionBasicConstraints { critical = true; cA = true }
        }
        verifyIssuerAuthentication(fixture.document)
        assertFailsWith<IllegalArgumentException> {
            verifyMdocCertificateProfile(fixture.document, MdocCertificateProfile.ISO_18013_5)
        }
    }

    @Test
    fun `tampered issuer signature is rejected without a certificate profile`() = runTest {
        val document = mdocCertificateFixture().document
        val signed = document.issuerSigned
        val badSignature = signed.issuerAuth.signature.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val tampered = document.copy(issuerSigned = IssuerSigned.fromIssuerSignedLists(
            signed.namespaces.orEmpty(), signed.issuerAuth.copy(signature = badSignature),
        ))
        assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(tampered) }
    }

    @Test
    fun `unrelated reordered and duplicate certificate chains remain rejected`() = runTest {
        val fixture = mdocCertificateFixture()
        val other = mdocCertificateFixture()
        val issuerSigned = fixture.document.issuerSigned
        val headers = issuerSigned.issuerAuth.unprotected
        val chain = requireNotNull(headers.x5chain)
        val badChains = listOf(chain.reversed(), chain + chain.first(), listOf(chain.first(), other.document.issuerSigned.issuerAuth.unprotected.x5chain!!.last()))
        for (invalid in badChains) {
            val document = fixture.document.copy(issuerSigned = IssuerSigned.fromIssuerSignedLists(issuerSigned.namespaces.orEmpty(), issuerSigned.issuerAuth.copy(
                unprotected = headers.copy(x5chain = invalid),
            )))
            assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(document) }
        }
        val missing = fixture.document.copy(issuerSigned = IssuerSigned.fromIssuerSignedLists(issuerSigned.namespaces.orEmpty(), issuerSigned.issuerAuth.copy(unprotected = CoseHeaders())))
        assertFailsWith<IllegalArgumentException> { verifyIssuerAuthentication(missing) }
    }
}
