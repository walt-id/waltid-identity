package id.walt.mdoc.verification

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.certificate.x509.validation.validator.X509CertificateBasicConstraintsValidator
import id.walt.certificate.x509.validation.validator.X509CertificateCaHasKeyCertSignKeyUsageValidator
import id.walt.certificate.x509.validation.validator.X509CertificateChainInOrderValidator
import id.walt.certificate.x509.validation.validator.X509CertificateSigningKeyUsageValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidityValidator
import id.walt.cose.protectedAlgorithm
import id.walt.cose.verify
import id.walt.crypto2.keys.Key
import id.walt.mdoc.issuance.requireMdocSignedWithinCertificateValidity
import id.walt.mdoc.objects.document.Document
import kotlinx.io.bytestring.ByteString
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant

data class IssuerAuthenticationVerification(
    val certificateChain: List<X509Certificate>,
    val signerKey: Key,
    val coseAlgorithm: Int,
)

/**
 * Verifies the issuer COSE signature and baseline validity, signing usage and included-chain constraints.
 * Trust anchoring remains the responsibility of VICAL or trusted-list policies.
 * Set [validateCertificateConstraints] to false only for compatibility/conformance
 * tooling that intentionally verifies possession without enforcing baseline certificate constraints.
 * Document-specific certificate profiles are checked separately by [verifyMdocCertificateProfile].
 */
suspend fun verifyIssuerAuthentication(
    document: Document,
    verificationTime: Instant? = null,
    validateCertificateConstraints: Boolean = true,
): IssuerAuthenticationVerification {
    // ISO 18013-5 places x5chain in the unprotected header. Readers also support
    // the protected-header location used by qualified and older implementations.
    val parsed = document.issuerSigned.getParsedIssuerAuthCrypto2()
    val certificateChain = parsed.x5c.map {
        X509CertificateUtil.parseCertificateDerEncoded(ByteString(Base64.decode(it)))
    }
    require(certificateChain.isNotEmpty()) { "Document signer certificate chain is empty" }
    val issuerAuth = document.issuerSigned.issuerAuth
    val algorithm = issuerAuth.protectedAlgorithm()
    require(issuerAuth.verify(parsed.signerKey, algorithm)) {
        "IssuerAuth COSE_Sign1 signature is invalid"
    }
    if (validateCertificateConstraints) {
        validateIssuerCertificateChain(certificateChain, verificationTime)
    }
    val mso = document.issuerSigned.decodeMobileSecurityObject()
    require(document.docType == mso.docType) { "Document docType differs from the signed MSO docType" }
    requireMdocSignedWithinCertificateValidity(mso.validityInfo.signed, certificateChain.first().data.validity)
    return IssuerAuthenticationVerification(certificateChain, parsed.signerKey, algorithm)
}

private suspend fun validateIssuerCertificateChain(
    certificateChain: List<X509Certificate>,
    verificationTime: Instant? = null,
) {
    require(certificateChain.isNotEmpty()) { "Document signer certificate chain is empty" }
    val certificateUtil = verificationTime?.let { issuerAuthenticationCertificateUtil(it) }
        ?: systemClockAuthenticationCertificateUtil
    // Check the supplied chain's signatures; IACA/VICAL policies establish external trust.
    val validationResult = certificateUtil.validateCertificateChain(
        certificateChain, InMemoryTrustStore(certificateChain.takeLast(1)),
    )
    if (validationResult.hasErrors) {
        val checks = validationResult.errorLog.map { it.validatorId }.distinct().sorted()
        throw DocumentSignerCertificateException(checks)
    }
}

/** Failed validator identifiers. Contains no certificate or disclosure values. */
class DocumentSignerCertificateException internal constructor(
    val checks: List<String>,
    message: String = "Document signer certificate chain contains errors: " + checks.joinToString(),
) : IllegalArgumentException(message)

private val systemClockAuthenticationCertificateUtil = issuerAuthenticationCertificateUtil()

private fun issuerAuthenticationCertificateUtil(verificationTime: Instant? = null): X509CertificateUtil =
    X509CertificateUtil {
        addValidators(
            X509CertificateBasicConstraintsValidator(leafCanBeCa = true),
            X509CertificateCaHasKeyCertSignKeyUsageValidator(),
            X509CertificateChainInOrderValidator(),
            X509CertificateSigningKeyUsageValidator(),
        )

        if (verificationTime != null) {
            addValidators(
                X509CertificateValidityValidator(
                    clock = object : Clock {
                        override fun now(): Instant {
                            return verificationTime
                        }
                    }
                ))
        }
    }
