package id.walt.certificate.x509

/**
 * Source of certificates the caller already trusts for this check. Populate it from local policy
 * independently of the presented chain.
 */
interface X509CertificateTrustStore {

    /**
     * Return every trusted candidate with the requested subject name, or an empty list. A rollover can
     * leave several keys under the same name.
     */
    fun findCertificateBySubjectDn(
        subjectDn: String
    ): List<X509Certificate>

}