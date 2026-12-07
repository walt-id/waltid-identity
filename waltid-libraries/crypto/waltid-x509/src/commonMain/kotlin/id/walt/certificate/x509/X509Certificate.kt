package id.walt.certificate.x509

import id.walt.certificate.x509.PemUtil.byteStringToBase64Pem
import id.walt.crypto.utils.ShaUtils
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.Key
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.toHexString
import kotlin.time.Instant

/**
 * A signed certificate as defined by [RFC 5280 §4.1](https://www.rfc-editor.org/rfc/rfc5280.html#section-4.1). Parsing exposes its fields. Validate a
 * path to your configured anchors before trusting them.
 */
interface X509Certificate {

    /** Subject, issuer, key, validity and extensions covered by the certificate signature. */
    val data: CertificateData

    /**
     * Display name for the signature algorithm. The default returns the dotted identifier for an unknown
     * algorithm.
     */
    val signatureAlgorithmName: String
        get() = X509SigningAlgorithmInfo.algorithmNameByOid(signatureAlgorithmOid)

    /** Object identifier of the algorithm used to sign the certificate. */
    val signatureAlgorithmOid: String
    /**
     * Signature bytes carried in the certificate signature bit string. Interpret them using the signature
     * algorithm.
     */
    val signatureValueRaw: ByteString
    /** Hexadecimal representation of the signature bytes. */
    val signatureValueHex: String
        get() = signatureValueRaw.toHexString()

    /**
     * SHA-256 of the complete DER certificate. Reissuing a certificate with the same key can change this
     * fingerprint.
     */
    val fingerprintSha256: ByteString

    /** Hexadecimal SHA-256 certificate fingerprint for comparison with a certificate pin. */
    val fingerprintSha256Hex: String
        get() = fingerprintSha256.toHexString()

    /** DER encoding of the complete signed certificate. */
    val encodedDer: ByteString

    /** PEM representation of the complete signed certificate. */
    val encodedPem: String
        get() = byteStringToBase64Pem(encodedDer, "CERTIFICATE")

    /**
     * Imports the subject key into the supplied runtime for verification. Successful import establishes no
     * certificate trust.
     */
    suspend fun restoreSubjectPublicKey(cryptoRuntime: CryptoRuntime): Key =
        data.subjectPublicKeyInfo.restore(cryptoRuntime)

    /** Compares certificates by the DER encoding of the entire signed certificate. */
    override fun equals(other: Any?): Boolean

    /** Uses the DER encoding to stay consistent with certificate equality. */
    override fun hashCode(): Int

    /**
     * Fields in the signed certificate body, including the subject information inherited from the request
     * model.
     */
    interface CertificateData : Pkcs10CertificateSigningRequest.RequestedCertificateData {
        /** X.509 version number, for example 3 for a version 3 certificate. */
        val version: Int

        /** Signed integer bytes of the serial number. Interpret the number together with its issuer. */
        val serialNumberRaw: ByteString
        /** Hexadecimal serial bytes, which can include a leading zero octet. */
        val serialNumberHex: String
            get() = serialNumberRaw.toHexString()

        /** Text form of the issuer distinguished name. Several issuers can share this name. */
        val issuerDn: String
        /** Encoded issuer distinguished name. */
        val issuerDnRaw: ByteString

        /** Time interval asserted by the issuer. Check it against the evaluation clock. */
        val validity: Validity
    }

    /**
     * Inclusive certificate validity interval under [RFC 5280 §4.1.2.5](https://www.rfc-editor.org/rfc/rfc5280.html#section-4.1.2.5).
     *
     * @constructor Records both bounds as supplied. Validation must still check their order and the
     *   evaluation time.
     */
    data class Validity(
        /** First instant at which the certificate is valid. */
        val notBefore: Instant,
        /** Last instant at which the certificate is valid. */
        val notAfter: Instant,
    )
    /** The public key and algorithm parameters in the certificate. See [PublicKeyInfo]. */
    typealias SubjectPublicKeyInfo = PublicKeyInfo
}