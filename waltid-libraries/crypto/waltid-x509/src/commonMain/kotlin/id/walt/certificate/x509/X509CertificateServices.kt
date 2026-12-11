package id.walt.certificate.x509

import id.walt.certificate.x509.validation.X509CertificateChainValidator
import id.walt.crypto2.CryptoRuntime

/**
 * Platform services used together by [X509CertificateUtil].
 *
 * @constructor Supply compatible key, signing and verification providers. Choose the chain validator and
 *   its anchors for your application.
 */
class X509CertificateServices(
    /** Runtime supplied to key and verification operations. */
    val cryptoRuntime: CryptoRuntime,
    /** Decoder for PEM and DER certificates. */
    val certificateParser: X509CertificateParser,
    /** Decoder for PEM certification requests. */
    val csrParser: Pkcs10CertificateSigningRequestParser,
    /** Provider that signs requests with the applicant key. */
    val csrSigner: Pkcs10CertificateSigningRequestSigner,
    /** Verifier for individual signatures, including certification request signatures. */
    val signatureValidator: SignatureValidator,
    /** Source of default serial numbers when building certificates. */
    val serialNumberGenerator: X509CertificateSerialNumberGenerator,
    /** Provider that converts keys and signs certificates. */
    val certificateSigner: X509CertificateSigner,
    /** Ordered checks and default trust anchors for chain validation. */
    val certificateChainValidator: X509CertificateChainValidator
) {
    /**
     * Creates a service set with the supplied replacements. Each null argument reuses the existing
     * instance, including its configuration.
     */
    fun copy(
        cryptoRuntime: CryptoRuntime? = null,
        certificateParser: X509CertificateParser? = null,
        csrParser: Pkcs10CertificateSigningRequestParser? = null,
        csrSigner: Pkcs10CertificateSigningRequestSigner? = null,
        signatureValidator: SignatureValidator? = null,
        serialNumberGenerator: X509CertificateSerialNumberGenerator? = null,
        certificateSigner: X509CertificateSigner? = null,
        certificateChainValidator: X509CertificateChainValidator? = null
    ): X509CertificateServices {
        return X509CertificateServices(
            cryptoRuntime ?: this.cryptoRuntime,
            certificateParser ?: this.certificateParser,
            csrParser ?: this.csrParser,
            csrSigner ?: this.csrSigner,
            signatureValidator ?: this.signatureValidator,
            serialNumberGenerator ?: this.serialNumberGenerator,
            certificateSigner ?: this.certificateSigner,
            certificateChainValidator ?: this.certificateChainValidator
        )
    }
}