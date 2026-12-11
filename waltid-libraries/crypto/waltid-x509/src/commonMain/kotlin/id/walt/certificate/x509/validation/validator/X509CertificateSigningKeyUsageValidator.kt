package id.walt.certificate.x509.validation.validator

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.certificate.x509.extension.KeyUsageExtension.KeyUsage
import id.walt.certificate.x509.validation.ValidationContext
import id.walt.certificate.x509.validation.ValidationResult

/** RFC 5280 section 4.2.1.3: an included keyUsage must permit the leaf's data-signing purpose. */
class X509CertificateSigningKeyUsageValidator : X509CertificateValidator {
    override val id = "signing-key-usage"

    override suspend fun accepts(context: ValidationContext, x509Certificate: X509Certificate) = context.isLeaf

    override suspend fun validate(context: ValidationContext, x509Certificate: X509Certificate) {
        val usage = x509Certificate.data.extensionKeyUsage ?: return // Absent keyUsage does not restrict the key.
        if (usage.keyPurposeIdList.none { it == KeyUsage.digitalSignature || it == KeyUsage.nonRepudiation }) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "Signing certificate keyUsage does not permit digitalSignature or contentCommitment")
        }
    }
}
