package id.walt.openid4vp.clientidprefix

import id.walt.certificate.x509.X509CertificateTrustStore
import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.registration.RegistrationCertificate
import id.walt.trust.decision.TrustDecisionEvaluator
import id.walt.registration.RegistrationCertificateTrustSettings

/** Wallet-controlled registrar trust, separate from access-certificate trust. */
data class RegistrationCertificateTrust(
    val anchors: X509CertificateTrustStore,
    /** Authenticated DID/pre-registered client IDs mapped to their registered semantic identifiers. */
    val subjects: Map<String, String> = emptyMap(),
    /** Optional application checker for status profiles beyond the default issuer-signed JWT list. */
    val checkStatus: (suspend (RegistrationCertificate) -> Unit)? = null,
    /** Explicitly trusted status signers, scoped to exact signed status-list URLs. */
    val statusSignerCertificates: Map<String, X509Certificate> = emptyMap(),
    /** Resolve linked registrar trust at validation time; null selects the configured registrar anchors. */
    val resolveRegistrarEvaluator: (suspend () -> TrustDecisionEvaluator?)? = null,
) {
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        anchors: X509CertificateTrustStore,
        subjects: Map<String, String> = emptyMap(),
        checkStatus: (suspend (RegistrationCertificate) -> Unit)? = null,
        statusSignerCertificates: Map<String, X509Certificate> = emptyMap(),
    ) : this(anchors, subjects, checkStatus, statusSignerCertificates, null)

    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        anchors: X509CertificateTrustStore = this.anchors,
        subjects: Map<String, String> = this.subjects,
        checkStatus: (suspend (RegistrationCertificate) -> Unit)? = this.checkStatus,
        statusSignerCertificates: Map<String, X509Certificate> = this.statusSignerCertificates,
    ): RegistrationCertificateTrust = copy(anchors, subjects, checkStatus, statusSignerCertificates, resolveRegistrarEvaluator)

}

fun RegistrationCertificateTrustSettings.toRegistrationTrust(): RegistrationCertificateTrust =
    RegistrationCertificateTrust(toTrustStore(), subjects,
        statusSignerCertificates = statusSignerCertificates.mapValues { X509CertificateUtil.parseCertificatePem(it.value) })
