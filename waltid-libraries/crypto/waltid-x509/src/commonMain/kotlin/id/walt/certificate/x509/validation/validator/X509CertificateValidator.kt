package id.walt.certificate.x509.validation.validator

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.validation.ValidationContext

/** One check in root-first chain validation. Keep per-run state in the supplied context. */
interface X509CertificateValidator {

    /**
     * Stable identifier attached to this check’s log entries. Use a distinct name when combining
     * validators.
     */
    val id: String

    /**
     * Returns whether this check applies to the current certificate. False skips the check without recording a failure.
     */
    suspend fun accepts(context: ValidationContext, x509Certificate: X509Certificate): Boolean = true

    /**
     * Checks the current certificate. Record a policy failure as an error in the context. Throwing aborts
     * validation without a completed verdict.
     */
    suspend fun validate(context: ValidationContext, x509Certificate: X509Certificate)

}