package id.walt.certificate.x509.profile

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.profile.IsoDocumentSignerX509CertificateProfile.profileDocumentSignerCertificate
import id.walt.certificate.x509.profile.IsoIaCaRootX509CertificateProfile.profileIaCaRootCertificate
import id.walt.certificate.x509.withCertificateTestKey
import id.walt.certificate.x509.validation.X509SingleCertificateValidator
import id.walt.crypto.keys.KeyType
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension.Companion.extensionExtendedKeyUsage
import kotlin.test.assertEquals

class IsoDocumentSignerX509CertificateProfileTest {

    //TODO: Add tests for all supported key types
    //      waltid-crypto only supports a subset of key types and every platform has a different set of supported key types
    @Test
    fun shouldCreateValidDocumentSignerCertificate() = runTest {
        withCertificateTestKey(KeyType.secp256r1) { rootCaKey ->
            val rootCert = X509CertificateUtil.createSelfSignedCertificate(rootCaKey) {
                profileIaCaRootCertificate(
                    issuerEmailAddress = "iaca@example.com",
                    issuerUri = "https://iaca.example.com",
                    issuerDnCountryCode = "AT",
                    issuerDnCommonName = "Example IACA for testing Document Signer Profile",
                )
            }

            withCertificateTestKey(KeyType.secp384r1) { subjectKey ->
                val mdl = "1.0.18013.5.1.2"
                val mdoc = "1.0.23220.4.1.2"
                val cases = listOf(
                    Triple(true, listOf(mdl), true), Triple(true, listOf(mdl, mdoc), true),
                    Triple(true, listOf(mdoc), false), Triple(false, listOf(mdl, mdoc), false),
                    Triple(true, listOf(mdl, "1.3.6.1.5.5.7.3.1"), false),
                )
                for ((isCritical, purposes, expected) in cases) {
                    val cert = X509CertificateUtil.createCertificate(rootCaKey, rootCert) {
                        profileDocumentSignerCertificate(
                            crlDistributionPointUri = "https://crl.walt.id/crl.der",
                            issuerEmailAddress = "office@walt.id",
                            subjectKey = subjectKey,
                            subjectDnCountryCode = "AT",
                            subjectDnStateOrProvinceName = "Styria",
                            subjectDnLocalityName = "Graz",
                            subjectDnOrganizationName = "Walt ID",
                            subjectDnCommonName = "My Document Signer Certificate",
                            subjectDnSerialNumber = "1234567"
                        )
                        extensionExtendedKeyUsage {
                            critical = isCritical
                            addKeyUsage(*purposes.toTypedArray())
                        }
                    }
                    val result = validator.validate(cert)
                    assertEquals(expected, result.valid, "critical=$isCritical purposes=$purposes")
                }
            }
        }
    }

    companion object {
        private val validator = X509SingleCertificateValidator(listOf(IsoDocumentSignerX509CertificateProfile))
    }
}
