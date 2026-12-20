package id.walt.mdoc.proximity

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.profile.IsoMdocRicalSignerX509CertificateProfile
import id.walt.certificate.x509.validation.ValidationContext
import id.walt.certificate.x509.validation.validator.X509CertificateChainInOrderValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidityValidator
import kotlin.time.Clock

/** Certificate validation for signed reader authority lists. */
object MdocX509CertificateUtil {

    /**
     * Checks issuer signatures, validity at `clock`, and the RICAL signer profile with
     * `acceptedCertificatePolicyOids`. Supply independent provider roots during validation.
     * The first protected certificate must be the profiled signer. Each subsequent certificate
     * must be its predecessor's issuer, without duplicates ([RFC 9360 §2](https://www.rfc-editor.org/rfc/rfc9360.html#section-2)).
     * Check the COSE signature and any required signer status separately.
     */
    fun mdocRicalSignerCertificateUtil(
        acceptedCertificatePolicyOids: Collection<String>,
        clock: Clock
    ): X509CertificateUtil =
        X509CertificateUtil {
            addValidators(
                X509CertificateChainInOrderValidator(),
                X509CertificateValidityValidator(allowValidityInFuture = false, clock = clock),
                object : X509CertificateValidator {
                    override val id: String = IsoMdocRicalSignerX509CertificateProfile.ID
                    private val delegate =
                        IsoMdocRicalSignerX509CertificateProfile(acceptedCertificatePolicyOids.toSet())

                    override suspend fun accepts(
                        context: ValidationContext,
                        x509Certificate: X509Certificate
                    ): Boolean = context.isLeaf

                    override suspend fun validate(
                        context: ValidationContext,
                        x509Certificate: X509Certificate
                    ) =
                        delegate.validate(
                            context,
                            x509Certificate
                        )
                })
        }
}