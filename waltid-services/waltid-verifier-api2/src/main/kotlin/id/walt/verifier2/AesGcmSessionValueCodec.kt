package id.walt.verifier2

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val NONCE_BYTES = 12
private const val TAG_BITS = 128
private const val TAG_BYTES = TAG_BITS / 8

/** A 32-byte AES-256 key. It never prints its bytes, so a log line or an error that names a key leaks nothing. */
class SessionEncryptionKey private constructor(bytes: ByteArray) {
    internal val spec = SecretKeySpec(bytes, "AES")

    override fun toString(): String = "[REDACTED]"

    companion object {
        const val HEX_LENGTH = 64

        /** Parses 64 hex characters. An error message never quotes the input, because the input is key material. */
        fun parse(hex: String): SessionEncryptionKey {
            require(hex.length == HEX_LENGTH) { "An encryption key must be $HEX_LENGTH hex characters, not ${hex.length}" }
            require(hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                "An encryption key must hold only the hex characters 0-9, a-f and A-F"
            }
            return SessionEncryptionKey(java.util.HexFormat.of().parseHex(hex))
        }

        /** Parses comma-separated keys, as one config value holds them. Blank entries are skipped. */
        fun parseList(csv: String): List<SessionEncryptionKey> =
            csv.split(',').map(String::trim).filter(String::isNotEmpty).mapIndexed { index, hex ->
                try {
                    parse(hex)
                } catch (cause: IllegalArgumentException) {
                    throw IllegalArgumentException("Fallback key $index: ${cause.message}")
                }
            }
    }
}

/**
 * Encrypts each session value with AES-256-GCM. The stored value is a fresh 12-byte nonce, then the ciphertext,
 * then the 16-byte tag.
 *
 * It encrypts with [primary]. It decrypts with [primary] and then with each of [fallbacks], so a key rotation needs
 * no migration. The GCM tag makes this trial safe: a wrong key fails, and never returns wrong plaintext.
 */
class AesGcmSessionValueCodec internal constructor(
    private val primary: SessionEncryptionKey,
    fallbacks: List<SessionEncryptionKey>,
    private val transformation: String,
) : VerificationSessionValueCodec {
    constructor(primary: SessionEncryptionKey, fallbacks: List<SessionEncryptionKey> = emptyList()) :
            this(primary, fallbacks, TRANSFORMATION)

    private val keys = listOf(primary) + fallbacks
    private val random = SecureRandom()

    init {
        // A JVM without a usable AES/GCM would otherwise start, and then fail every request.
        try {
            check(decode("", 0, encode("", 0, ByteArray(0))).isEmpty())
        } catch (cause: GeneralSecurityException) {
            throw IllegalStateException("This JVM cannot run $transformation", cause)
        }
    }

    /** How many decrypt-only keys this codec holds. */
    val fallbackCount: Int get() = keys.size - 1

    override fun encode(sessionId: String, version: Long, value: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        // A Cipher holds state and is not thread-safe, so each call gets its own.
        val cipher = Cipher.getInstance(transformation)
        cipher.init(Cipher.ENCRYPT_MODE, primary.spec, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(sessionValueAad(sessionId, version))
        return nonce + cipher.doFinal(value)
    }

    override fun decode(sessionId: String, version: Long, stored: ByteArray): ByteArray {
        if (stored.size < NONCE_BYTES + TAG_BYTES) {
            throw UndecodableSessionValueException("The stored value is shorter than a nonce and a tag")
        }
        val aad = sessionValueAad(sessionId, version)
        for (key in keys) {
            val cipher = Cipher.getInstance(transformation)
            cipher.init(Cipher.DECRYPT_MODE, key.spec, GCMParameterSpec(TAG_BITS, stored, 0, NONCE_BYTES))
            cipher.updateAAD(aad)
            try {
                return cipher.doFinal(stored, NONCE_BYTES, stored.size - NONCE_BYTES)
            } catch (_: AEADBadTagException) {
                continue
            }
        }
        throw UndecodableSessionValueException("No configured key decrypts the stored value for its session id and version")
    }

    override fun toString(): String = "AES-256-GCM with 1 primary key and $fallbackCount fallback keys"
}

/**
 * The AAD of a session value: the session id's UTF-8 bytes, then the version as an 8-byte big-endian signed
 * integer. The version has a fixed width at the end, so two different (id, version) pairs never give the same bytes.
 */
internal fun sessionValueAad(sessionId: String, version: Long): ByteArray {
    val id = sessionId.encodeToByteArray()
    return ByteBuffer.allocate(id.size + Long.SIZE_BYTES).put(id).putLong(version).array()
}
