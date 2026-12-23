package id.walt.certificate.x509

import id.walt.certificate.x509.PemUtil.byteStringToBase64Pem
import id.walt.crypto.utils.ShaUtils
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.keys.StoredKey.Companion.CURRENT_VERSION
import id.walt.crypto2.serialization.BinaryData
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.toHexString
import kotlin.io.encoding.Base64

/**
 * The subject public key and algorithm parameters described by [RFC 5280 §4.1.2.7](https://www.rfc-editor.org/rfc/rfc5280.html#section-4.1.2.7).
 *
 * SubjectPublicKeyInfo  ::=  SEQUENCE  {
 *      algorithm            AlgorithmIdentifier,
 *      subjectPublicKey     BIT STRING  }
 */
interface PublicKeyInfo {
    /**
     * Dotted identifier of the subject key algorithm. The issuer can use a different algorithm to sign the
     * certificate.
     */
    val algorithmOid: String
    /** Display label if available. The default returns the identifier for unknown algorithms. */
    val algorithmName: String?
        get() = X509SigningAlgorithmInfo.algorithmNameByOid(algorithmOid)

    /** Named curve identifier when present, otherwise null. */
    val ellipticCurveOid: String?

    /**
     * Public key bytes without the surrounding algorithm identifier. Use encodedDer for the complete structure.
     */
    val keyValueRaw: ByteString
    /** Hexadecimal encoding of the key bytes alone. */
    val keyValueHex: String
        get() = keyValueRaw.toHexString()
    /** Standard Base64 encoding of the key bytes alone. */
    val keyValueBase64: String
        get() = Base64.Default.encode(keyValueRaw.toByteArray())

    /**
     * SHA-1 of the public key bytes, used as a key identifier. Verify trust separately.
     */
    val keyId: ByteString
        get() = ByteString(ShaUtils.sha1(keyValueRaw.toByteArray()))

    /** RSA modulus size in bits, or null for another key type. */
    val rsaKeyLengthBits: Int?

    /**
     * X509 SubjectPublicKeyInfo encoded as DER
     */
    val encodedDer: ByteString

    /** Complete public key information in a PUBLIC KEY PEM block. */
    val encodedPem: String
        get() = byteStringToBase64Pem(encodedDer, "PUBLIC KEY")

    /**
     * Verification-only software key record built from the public DER bytes. Unsupported algorithms or
     * missing key parameters can prevent conversion.
     */
    val keySpec: StoredKey.Software
        get() {
            return StoredKey.Software(
                version = CURRENT_VERSION,
                id = KeyId(keyId.toHexString()),
                spec = X509SigningAlgorithmInfo.keySpecByOid(
                    keyAlgorithmOid = algorithmOid,
                    curveOid = ellipticCurveOid,
                    rsaKeyLengthBits = rsaKeyLengthBits
                ),
                usages = setOf(KeyUsage.VERIFY),
                material = EncodedKey.SpkiDer(BinaryData(encodedDer.toByteArray()))
            )
        }

    /**
     * Asks the supplied runtime to import this public key for verification. The runtime must support the
     * key specification.
     */
    suspend fun restore(runtime: CryptoRuntime): Key {
        return runtime.restore(RestoreKey(keySpec))
    }

    /**
     * The restore adapter is private. Import a key through [PublicKeyInfo.restore] on the parsed key
     * information.
     */
    companion object {
        private class RestoreKey(override val storedKey: StoredKey.Software) : SoftwareKey
    }
}
