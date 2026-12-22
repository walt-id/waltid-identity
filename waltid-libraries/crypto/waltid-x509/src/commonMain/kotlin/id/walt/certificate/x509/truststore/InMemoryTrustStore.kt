package id.walt.certificate.x509.truststore

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateTrustStore
import kotlinx.io.bytestring.ByteString

/**
 * A trust store held in memory.
 *
 * Several certificates may share one subject DN (e.g. a CA key rollover); all of them are kept and
 * returned by [findCertificateBySubjectDn]. The store identifies certificates by their SHA-256
 * fingerprint so issuers can reuse the same serial number without overwriting each other.
 *
 * @constructor Starts with the supplied trust anchors, or an empty store. Only add independently trusted certificates.
 */
class InMemoryTrustStore(trustedCertificates: List<X509Certificate> = emptyList()) : X509CertificateTrustStore {

    private val internalSubjectDnMap: MutableMap<String, MutableMap<ByteString, X509Certificate>> = mutableMapOf()

    init {
        trustedCertificates.forEach {
            addCertificate(it)
        }
    }

    /** Returns true when no trusted certificate has been added. */
    fun isEmpty(): Boolean = internalSubjectDnMap.isEmpty()

    /**
     * Returns all entries with this exact subject name string. An empty list means the store has no
     * candidate.
     */
    override fun findCertificateBySubjectDn(subjectDn: String): List<X509Certificate> =
        internalSubjectDnMap[subjectDn]?.values?.toList()
            ?: emptyList()

    /** Adds an anchor for future lookups. Adding the same certificate again leaves a single entry. */
    fun addCertificate(cert: X509Certificate) {
        val certificatesForDn = internalSubjectDnMap.getOrPut(cert.data.subjectDn) { mutableMapOf() }
        certificatesForDn[cert.fingerprintSha256] = cert
    }
}
