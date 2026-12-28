package id.walt.registration

import id.walt.certificate.x509.X509CertificateTrustStore
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import kotlinx.serialization.Serializable

/** Shared API/mobile configuration; registrar anchors are separate from access-certificate anchors. */
@Serializable
data class RegistrationCertificateTrustSettings(
    val trustAnchors: List<String> = emptyList(),
    val subjects: Map<String, String> = emptyMap(),
    /** Explicit status-list URL to trusted signer PEM certificate. No signer discovery is performed. */
    val statusSignerCertificates: Map<String, String> = emptyMap(),
) {
    init {
        require(trustAnchors.all(String::isNotBlank)) { "Registration trust anchors cannot contain blank certificates" }
        trustAnchors.forEach(X509CertificateUtil::parseCertificatePem)
        require(statusSignerCertificates.keys.all(String::isNotBlank)) { "Status-list URLs cannot be blank" }
        statusSignerCertificates.values.forEach(X509CertificateUtil::parseCertificatePem)
        require(subjects.all { (clientId, subject) -> clientId.isNotBlank() && subject.isNotBlank() }) {
            "Registration subject bindings cannot be blank"
        }
    }

    fun toTrustStore(): X509CertificateTrustStore =
        InMemoryTrustStore(trustAnchors.map(X509CertificateUtil::parseCertificatePem))
}
