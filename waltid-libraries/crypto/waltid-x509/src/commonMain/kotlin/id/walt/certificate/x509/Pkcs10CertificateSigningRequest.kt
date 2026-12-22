package id.walt.certificate.x509

import id.walt.certificate.x509.PemUtil.byteStringToBase64Pem
import id.walt.certificate.x509.extension.ExtensionContainer
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.toHexString

/**
 * A [PKCS #10 request](https://www.rfc-editor.org/rfc/rfc2986.html#section-4). Verify its signature and
 * authorize the requested identity and extensions before issuing a certificate.
 */
interface Pkcs10CertificateSigningRequest {

    /**
     * Subject, public key and extensions requested by the applicant. The issuer chooses which claims to
     * certify.
     */
    val requestedCertificate: RequestedCertificateData

    /**
     * Display name for the signature algorithm. The default returns the dotted identifier for an unknown
     * algorithm.
     */
    val signatureAlgorithmName: String
        get() = X509SigningAlgorithmInfo.algorithmNameByOid(signatureAlgorithmOid)

    /** Object identifier of the algorithm used to sign the request. */
    val signatureAlgorithmOid: String
    /**
     * Signature bytes carried in the request signature bit string. Interpret them using the signature
     * algorithm.
     */
    val signatureValueRaw: ByteString
    /** Hexadecimal representation of the signature bytes. */
    val signatureValueHex: String
        get() = signatureValueRaw.toHexString()

    /** DER encoding of the complete signed request. */
    val encodedDer: ByteString

    /** PEM representation of the complete signed request. */
    val encodedPem: String
        get() = byteStringToBase64Pem(encodedDer, "CERTIFICATE REQUEST")

    /**
     * Subject fields shared by a certification request and an issued certificate. Builders can defer key
     * encoding until signing.
     */
    interface RequestedCertificateData : ExtensionContainer {
        /** Text form of the subject distinguished name. Formatting can differ by platform. */
        val subjectDn: String
        /** Encoded subject name. Use this form to carry the name forward without reformatting it. */
        val subjectDnRaw: ByteString
        /** Public key associated with the subject, including the algorithm identifier. */
        val subjectPublicKeyInfo: SubjectPublicKeyInfo
    }

    /** The public key and algorithm parameters in the request. See [PublicKeyInfo]. */
    typealias SubjectPublicKeyInfo = PublicKeyInfo
}