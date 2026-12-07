package id.walt.certificate.x509

import id.walt.certificate.x509.builder.X509CertificateDataBuilder
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.Key
import id.walt.crypto.keys.Key as Crypto1Key

/** Platform operations for exporting public key information and signing a prepared certificate body. */
interface X509CertificateSigner {

    /** Exports the crypto2 key’s public information. The provider must support public key export. */
    suspend fun convertKeyToPublicKeyInfo(key: Key): PublicKeyInfo

    /** Exports the public information of a legacy key using the platform provider. */
    suspend fun convertKeyToPublicKeyInfo(key: Crypto1Key): PublicKeyInfo

    /**
     * Signs the builder contents using the issuer key and a compatible signature algorithm. The issuer must
     * authorize the subject and extensions.
     */
    suspend fun signCertificate(
        issuerKey: Key,
        signatureAlgorithm: SignatureAlgorithm,
        builder: X509CertificateDataBuilder
    ): X509Certificate

    /**
     * Signs the builder contents with a legacy issuer key. The provider chooses the signing algorithm for
     * that key.
     */
    suspend fun signCertificate(
        issuerKey: Crypto1Key,
        builder: X509CertificateDataBuilder
    ): X509Certificate

}