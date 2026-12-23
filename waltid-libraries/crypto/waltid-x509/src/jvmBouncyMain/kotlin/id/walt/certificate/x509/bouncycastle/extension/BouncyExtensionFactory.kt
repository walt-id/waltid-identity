package id.walt.certificate.x509.bouncycastle.extension

import id.walt.certificate.x509.PublicKeyInfo
import id.walt.certificate.x509.extension.*
import kotlinx.io.bytestring.ByteString
import org.bouncycastle.asn1.ASN1BitString
import org.bouncycastle.asn1.ASN1Object
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.x509.Extension as BouncyCastleExtension

object BouncyExtensionFactory {


    fun parseExtension(extension: BouncyCastleExtension): Extension = when (extension.extnId.id) {
        AuthorityKeyIdentifierExtension.OID -> BouncyAuthorityKeyIdentifierExtension(extension)
        BasicConstraintsExtension.OID -> BouncyBasicConstraintsExtension(extension)
        KeyUsageExtension.OID -> BouncyKeyUsageExtension(extension)
        ExtendedKeyUsageExtension.OID -> BouncyExtendedKeyUsageExtension(extension)
        SubjectAlternativeNameExtension.OID -> BouncySubjectAlternativeNameExtension(extension)
        IssuerAlternativeNameExtension.OID -> BouncyIssuerAlternativeNameExtension(extension)
        SubjectKeyIdentifierExtension.OID -> BouncySubjectKeyIdentifierExtension(extension)
        CrlDistributionPointsExtension.OID -> BouncyCrlDistributionPointsExtension(extension)
        CertificatePoliciesExtension.OID -> BouncyCertificatePoliciesExtension(extension)
        AuthorityInfoAccessExtension.OID -> BouncyAuthorityInfoAccessExtension(extension)
        QcStatementsExtension.OID -> BouncyQcStatementsExtension(extension)
        CertificateStatusIndicator.VALIDITY_ASSURED, CertificateStatusIndicator.NO_REVOCATION_AVAILABLE ->
            CertificateStatusIndicator(extension.extnId.id, extension.isCritical, ByteString(extension.extnValue.octets))
        else -> BouncyGenericExtension(extension)
    }

    fun createExtension(extension: Extension): BouncyCastleExtension = when (extension) {
        is BasicConstraintsExtension -> createExtension(
            extension,
            BouncyBasicConstraintsExtension.createExtension(extension)
        )

        is KeyUsageExtension -> createExtension(extension, BouncyKeyUsageExtension.createExtension(extension))
        is ExtendedKeyUsageExtension -> createExtension(
            extension,
            BouncyExtendedKeyUsageExtension.createExtension(extension)
        )

        is SubjectAlternativeNameExtension -> createExtension(
            extension,
            BouncySubjectAlternativeNameExtension.createExtension(extension)
        )

        is IssuerAlternativeNameExtension -> createExtension(
            extension,
            BouncyIssuerAlternativeNameExtension.createExtension(extension)
        )

        is CrlDistributionPointsExtension -> createExtension(
            extension,
            BouncyCrlDistributionPointsExtension.createExtension(extension)
        )

        is CertificatePoliciesExtension -> createExtension(
            extension,
            BouncyCertificatePoliciesExtension.createExtension(extension)
        )

        is AuthorityInfoAccessExtension -> createExtension(
            extension,
            BouncyAuthorityInfoAccessExtension.createExtension(extension)
        )

        is QcStatementsExtension -> createExtension(
            extension,
            BouncyQcStatementsExtension.createExtension(extension)
        )

        is CertificateStatusIndicator -> BouncyCastleExtension(ASN1ObjectIdentifier(extension.oid), extension.critical, extension.valueDer.toByteArray())

        else -> error("Unknown BouncyCastleExtension type: ${extension::class.qualifiedName}")
    }

    fun createAuthorityKeyIdentifierExtension(
        extension: AuthorityKeyIdentifierExtension,
        authorityPublicKey: PublicKeyInfo
    ): BouncyCastleExtension =
        createExtension(extension, BouncyAuthorityKeyIdentifierExtension.createExtension(extension, authorityPublicKey))


    fun createSubjectKeyIdentifierExtension(
        extension: SubjectKeyIdentifierExtension,
        subjectPublicKey: PublicKeyInfo
    ): BouncyCastleExtension =
        createExtension(extension, BouncySubjectKeyIdentifierExtension.createExtension(extension, subjectPublicKey))

    fun createExtension(extension: Extension, extensionData: ASN1Object): BouncyCastleExtension {
        val id = ASN1ObjectIdentifier(extension.oid)
        return BouncyCastleExtension(id, extension.critical, extensionData.encoded)
    }
}