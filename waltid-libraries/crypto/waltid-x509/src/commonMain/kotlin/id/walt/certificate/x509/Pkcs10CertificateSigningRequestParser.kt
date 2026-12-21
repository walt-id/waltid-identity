package id.walt.certificate.x509

/** Decoder for PEM certification requests. Verify the signature separately. */
interface Pkcs10CertificateSigningRequestParser {
    /** Decodes one PEM request. Malformed or unsupported input can throw. */
    fun parseCertificateSigningRequestPem(pem: String): Pkcs10CertificateSigningRequest
}