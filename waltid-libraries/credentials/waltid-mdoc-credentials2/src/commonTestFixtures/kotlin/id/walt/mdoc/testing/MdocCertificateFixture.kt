@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.testing

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.builder.X509CertificateDataBuilder
import id.walt.certificate.x509.extension.CrlDistributionPointsExtension.Companion.extensionCrlDistributionPoints
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.certificate.x509.extension.KeyUsageExtension.KeyUsage
import id.walt.certificate.x509.profile.EtsiPidProviderX509CertificateProfile.profileEtsiPidProviderCertificate
import id.walt.certificate.x509.profile.IsoDocumentSignerX509CertificateProfile.profileDocumentSignerCertificate
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.toCoseKey
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage as CryptoKeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.verification.MdocCertificateProfile
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.uuid.Uuid

internal data class MdocCertificateFixture(val document: Document, val certificates: List<X509Certificate>)

/** Synthetic certificates and keys only; shared by core, policy and service regression tests. */
internal suspend fun mdocCertificateFixture(
    profile: MdocCertificateProfile? = null,
    docType: String = "eu.europa.ec.eudi.pid.1",
    namespace: String = "org.example",
    customize: X509CertificateDataBuilder.() -> Unit = {},
): MdocCertificateFixture {
    val runtime = X509CertificateUtil.services.cryptoRuntime
    suspend fun key() = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
        KeyId(Uuid.random().toString()), KeySpec.Ec(EcCurve.P256), setOf(CryptoKeyUsage.SIGN, CryptoKeyUsage.VERIFY),
    ))
    val rootKey = key()
    val signer = key()
    val holder = key()
    val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
    val now = Clock.System.now()
    val root = X509CertificateUtil.createSelfSignedCertificate(rootKey, algorithm) {
        subjectDn = "CN=Profile Test IACA,O=Test,OrganizationIdentifier=VATAT-U99999999,C=AT"
        validity = X509Certificate.Validity(now - 1.days, now + 2000.days)
        extensionBasicConstraints { critical = true; cA = true }
        extensionKeyUsage { critical = true; addKeyUsage(KeyUsage.keyCertSign) }
    }
    val leaf = X509CertificateUtil.createCertificate(rootKey, root, algorithm) {
        when (profile) {
            MdocCertificateProfile.ISO_18013_5 -> profileDocumentSignerCertificate(
                crlDistributionPointUri = "https://example.com/crl", issuerUri = "https://example.com",
                subjectKey = signer, subjectDn = "CN=Profile Test Signer,C=AT",
            )
            MdocCertificateProfile.ETSI_PID -> {
                profileEtsiPidProviderCertificate(
                    subjectKey = signer, subjectDn = "CN=Test PID Provider,O=Test,OrganizationIdentifier=VATAT-U12345678,C=AT",
                    certificatePolicyOids = listOf("0.4.0.194112.1.1"), caIssuerUri = "https://example.com/ca",
                )
                extensionCrlDistributionPoints { addUriDistributionPoint("http://example.com/test.crl") }
            }
            else -> {
                subjectDn = "CN=Generic mdoc Signer"
                subjectPublicKey(signer)
                extensionBasicConstraints { critical = true; cA = false }
                extensionKeyUsage { critical = false; addKeyUsage(KeyUsage.digitalSignature) }
            }
        }
        validity = X509Certificate.Validity(now - 1.days, now + if (profile == MdocCertificateProfile.ISO_18013_5) 400.days else 700.days)
        customize()
    }
    val certificates = listOf(leaf, root)
    val issuerSigned = MdocIssuer.issueUniversal(
        issuerKey = signer, signatureAlgorithm = Cose.Algorithm.ES256,
        issuerCertificate = certificates.map { CoseCertificate(it.encodedDer.toByteArray()) },
        holderKey = (requireNotNull(holder.capabilities.publicKeyExporter).exportPublicKey() as EncodedKey.Jwk).toCoseKey(),
        docType = docType,
        data = MdocIssuer.MdocUniversalIssuanceData(mapOf(namespace to buildJsonObject { put("family_name", "Example") })),
    )
    return MdocCertificateFixture(Document(docType, issuerSigned, null), certificates)
}
