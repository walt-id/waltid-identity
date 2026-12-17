package id.walt.openid4vp.clientidprefix

import id.walt.certificate.x509.X509CertificateTrustStore
import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.registration.RegistrationCertificate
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
)

fun RegistrationCertificateTrustSettings.toRegistrationTrust(): RegistrationCertificateTrust =
    RegistrationCertificateTrust(toTrustStore(), subjects,
        statusSignerCertificates = statusSignerCertificates.mapValues { X509CertificateUtil.parseCertificatePem(it.value) })
