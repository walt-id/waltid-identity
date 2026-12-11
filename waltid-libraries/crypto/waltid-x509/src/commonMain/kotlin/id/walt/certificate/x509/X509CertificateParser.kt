package id.walt.certificate.x509

import kotlinx.io.bytestring.ByteString

/** Decodes a single certificate. Inspect or validate the result before relying on its contents. */
interface X509CertificateParser {

    /** Reads a PEM certificate block. Invalid input can throw. */
    fun parseCertificatePem(pem: String): X509Certificate

    /** Reads the complete DER certificate bytes. Invalid input can throw. */
    fun parseCertificateDerEncoded(derEncoded: ByteString): X509Certificate
}