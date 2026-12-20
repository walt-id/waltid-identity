package id.walt.mdoc.readertrust

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.profile.IsoMdocReaderAuthenticationX509CertificateProfile
import id.walt.certificate.x509.validation.ValidationContext
import id.walt.certificate.x509.validation.ValidationResult
import id.walt.certificate.x509.validation.validator.X509CertificateChainInOrderValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidityValidator
import kotlin.time.Clock

/** Factories for the certificate checks shared by ISO mdoc reader verifiers. */
object MdocReaderAuthenticationCertificateUtil {

    /**
     * Builds a leaf-first chain validator for the ISO reader profile, issuer signatures and validity at `clock`.
     * Supply independent Reader CA roots when validating. Check request signatures and status separately.
     */
    fun mdocReaderAuthentication(clock: Clock): X509CertificateUtil =
        X509CertificateUtil {
            addValidators(
                X509CertificateValidityValidator(allowValidityInFuture = false, clock = clock),
                X509CertificateChainInOrderValidator(),
                object : X509CertificateValidator {
                    override val id: String = IsoMdocReaderAuthenticationX509CertificateProfile.ID

                    override suspend fun accepts(
                        context: ValidationContext,
                        x509Certificate: X509Certificate
                    ): Boolean = context.isLeaf

                    override suspend fun validate(
                        context: ValidationContext,
                        x509Certificate: X509Certificate
                    ) {
                        IsoMdocReaderAuthenticationX509CertificateProfile.validate(
                            context,
                            x509Certificate
                        )
                        validateChainLength(context, x509Certificate)
                    }

                    private fun validateChainLength(
                        context: ValidationContext,
                        x509Certificate: X509Certificate
                    ) {
                        if (context.chainLength < 2) {
                            val trustedIssuers =
                                context.findCertificateBySubjectDn(x509Certificate.data.issuerDn)
                            if (trustedIssuers.isEmpty()) {
                                context.addLogEntry(
                                    ValidationResult.Severity.ERROR, "chain-length",
                                    "A reader end-entity certificate cannot be its own trust anchor"
                                )
                            }
                        }
                    }
                })
        }
}
