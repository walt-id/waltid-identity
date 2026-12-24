@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.wallet2.issuance

import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension
import id.walt.cose.coseCompliantCbor
import id.walt.credentials.CredentialParser
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.keys.toPublicJwk
import id.walt.mdoc.issuance.MdlAge
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.testing.mdocCertificateFixture
import id.walt.mdoc.verification.MdocCertificateProfile
import id.walt.mdoc.verification.verifyIssuerAuthentication
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.trust.IssuerNotTrustedException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MdocReceiptTrustTest {
    @Test
    fun pinnedMdlSignerMustMeetTheIsoProfile() = runTest {
        val valid = mdocCertificateFixture(MdocCertificateProfile.ISO_18013_5, MdlAge.DOC_TYPE, MdlAge.NAMESPACE)
        val missingUsage = mdocCertificateFixture(MdocCertificateProfile.ISO_18013_5, MdlAge.DOC_TYPE, MdlAge.NAMESPACE) {
            extensions.remove(ExtendedKeyUsageExtension.OID)
        }
        assertReceiptAndRegistration(valid.document, accepted = true)
        assertReceiptAndRegistration(missingUsage.document, accepted = false)
    }

    @Test
    fun signedPidNamespaceRequiresTheEtsiProfile() = runTest {
        val namespace = "eu.europa.ec.eudi.pid.1"
        val pid = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID, namespace = namespace)
        val genericSigner = mdocCertificateFixture(namespace = namespace)
        assertReceiptAndRegistration(pid.document, accepted = true)
        assertReceiptAndRegistration(genericSigner.document, accepted = false)
    }

    @Test
    fun genericDocumentDoesNotRequireAnUnrelatedProfile() = runTest {
        val photoId = mdocCertificateFixture(docType = "org.iso.23220.photoid.1")
        assertReceiptAndRegistration(photoId.document, accepted = true)
    }

    private suspend fun assertReceiptAndRegistration(document: Document, accepted: Boolean) {
        // Every fixture passes baseline authentication and has a matching pin, including the rejected cases.
        val signer = verifyIssuerAuthentication(document).signerKey
        val jwk = requireNotNull(signer.capabilities.publicKeyExporter).exportPublicKey().toPublicJwk(signer.spec)
        val issuer = "https://issuer.example"
        val pin = CredentialReceiptAuthority.Mdoc(issuer, jwk.data.toByteArray().decodeToString())
        val trust = CredentialReceiptTrust(listOf(pin))
        val raw = coseCompliantCbor.encodeToByteArray(Document.serializer(), document).encodeToBase64Url()
        val credential = CredentialParser.detectAndParse(raw).second
        val stored = StoredCredential("stored", credential, metadata = receiptMetadata(null, issuer))

        if (accepted) {
            trust.verify(issuer, credential)
        } else {
            assertFailsWith<IssuerNotTrustedException> { trust.verify(issuer, credential) }
        }
        assertEquals(accepted, trust.permitsRegistration(stored))
        assertEquals(accepted, trust.authenticatesOrigin(issuer, stored))
    }
}
