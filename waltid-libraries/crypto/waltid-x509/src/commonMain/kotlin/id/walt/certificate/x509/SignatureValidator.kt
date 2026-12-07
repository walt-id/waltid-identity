package id.walt.certificate.x509

import id.walt.crypto2.CryptoRuntime

/**
 * Checks individual signatures. Enforce trust anchors, validity and the intended certificate use
 * separately.
 */
interface SignatureValidator {

    /** Provider label used in verification diagnostics. */
    val name: String

    /**
     * Returns whether the certificate signature verifies with the proposed issuer key. Unsupported
     * algorithms and malformed inputs can throw.
     */
    suspend fun validateCertificateSignature(
        cryptoRuntime: CryptoRuntime,
        issuerPublicKey: X509Certificate.SubjectPublicKeyInfo,
        certificate: X509Certificate
    ): Boolean

    /**
     * Checks the request signature with its embedded public key. A valid signature leaves the requested
     * identity and extensions for the issuer to authorize.
     */
    suspend fun validateCsrSignature(
        cryptoRuntime: CryptoRuntime,
        csr: Pkcs10CertificateSigningRequest
    ): Boolean
}