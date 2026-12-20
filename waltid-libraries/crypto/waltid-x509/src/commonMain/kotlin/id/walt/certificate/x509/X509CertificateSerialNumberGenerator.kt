package id.walt.certificate.x509

import kotlinx.io.bytestring.ByteString

/**
 * Supplies certificate serial numbers. Issuers must ensure uniqueness within each issuer as required by
 * [RFC 5280 §4.1.2.2](https://www.rfc-editor.org/rfc/rfc5280.html#section-4.1.2.2).
 */
interface X509CertificateSerialNumberGenerator {
    /**
     * Returns the next positive serial number as big-endian signed integer bytes for the certificate
     * signer.
     */
    fun next(): ByteString
}