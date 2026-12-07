package id.walt.certificate.x509

import id.walt.certificate.x509.builder.Pkcs10CertificateSigningRequestBuilder
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.Key
import id.walt.crypto.keys.Key as Crypto1Key

/** Signs certification requests with the holder key whose public part goes into the request. */
interface Pkcs10CertificateSigningRequestSigner {

    /**
     * Signs the requested subject and extensions using a compatible algorithm. Key access or signing can
     * fail.
     */
    suspend fun signCsr(
        holderKey: Key,
        signatureAlgorithm: SignatureAlgorithm,
        csrBuilder: Pkcs10CertificateSigningRequestBuilder
    ): Pkcs10CertificateSigningRequest

    /**
     * Signs with a legacy key. Use the overload that takes an explicit signature algorithm for crypto2
     * keys.
     */
    @Deprecated("Use crypto2 key method instead")
    suspend fun signCsr(
        holderKey: Crypto1Key,
        csrBuilder: Pkcs10CertificateSigningRequestBuilder
    ): Pkcs10CertificateSigningRequest
}