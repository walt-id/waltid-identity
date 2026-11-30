package id.walt.verifier2

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** The AES-256-GCM session codec on its own. None of these needs a Redis. */
class AesGcmSessionValueCodecTest {

    private val oldKeyHex = "1f".repeat(32)
    private val newKeyHex = "2e".repeat(32)
    private val oldKey = SessionEncryptionKey.parse(oldKeyHex)
    private val newKey = SessionEncryptionKey.parse(newKeyHex)
    private val codec = AesGcmSessionValueCodec(oldKey)
    private val value = """{"id":"session-a","statusReason":"a claim value"}""".encodeToByteArray()

    private fun hex(text: String): ByteArray = java.util.HexFormat.of().parseHex(text)

    // --- Round trip and format ---

    @Test
    fun `a value decodes to what was encoded`() {
        assertContentEquals(value, codec.decode("session-a", 3, codec.encode("session-a", 3, value)))
    }

    @Test
    fun `the stored value is a 12-byte nonce, the ciphertext and a 16-byte tag`() {
        assertEquals(12 + value.size + 16, codec.encode("session-a", 0, value).size)
    }

    @Test
    fun `the stored value does not hold the plaintext`() {
        val stored = codec.encode("session-a", 0, value).decodeToString()

        assertFalse("a claim value" in stored)
    }

    @Test
    fun `1000 encodes give 1000 distinct nonces`() {
        val nonces = List(1000) { codec.encode("session-a", 0, value).copyOfRange(0, 12).toList() }

        assertEquals(1000, nonces.toSet().size)
    }

    // --- What the tag and the AAD refuse ---

    @Test
    fun `a value with one changed byte does not decode`() {
        val stored = codec.encode("session-a", 0, value)
        stored[stored.size / 2] = (stored[stored.size / 2].toInt() xor 1).toByte()

        assertFailsWith<UndecodableSessionValueException> { codec.decode("session-a", 0, stored) }
    }

    @Test
    fun `a value moved to another session id does not decode`() {
        val stored = codec.encode("session-a", 0, value)

        assertFailsWith<UndecodableSessionValueException> { codec.decode("session-b", 0, stored) }
    }

    @Test
    fun `a value moved to another version does not decode`() {
        val stored = codec.encode("session-a", 0, value)

        assertFailsWith<UndecodableSessionValueException> { codec.decode("session-a", 1, stored) }
    }

    /** Without the length check, GCMParameterSpec throws IllegalArgumentException for a value shorter than the nonce. */
    @Test
    fun `a value shorter than a nonce does not decode`() {
        assertFailsWith<UndecodableSessionValueException> { codec.decode("session-a", 0, ByteArray(11)) }
    }

    @Test
    fun `a plaintext value does not decode`() {
        assertFailsWith<UndecodableSessionValueException> { codec.decode("session-a", 0, value) }
    }

    // --- The AAD encoding ---

    @Test
    fun `the AAD is the UTF-8 session id, then the version as 8 big-endian bytes`() {
        assertContentEquals(hex("616263" + "0000000000000102"), sessionValueAad("abc", 258))
    }

    // --- Rotation ---

    @Test
    fun `a value under a fallback key decodes`() {
        val stored = AesGcmSessionValueCodec(oldKey).encode("session-a", 0, value)

        assertContentEquals(value, AesGcmSessionValueCodec(newKey, listOf(oldKey)).decode("session-a", 0, stored))
    }

    @Test
    fun `a new value is encrypted under the primary key`() {
        val stored = AesGcmSessionValueCodec(newKey, listOf(oldKey)).encode("session-a", 0, value)

        assertContentEquals(value, AesGcmSessionValueCodec(newKey).decode("session-a", 0, stored))
    }

    @Test
    fun `a value under a dropped fallback key does not decode`() {
        val stored = AesGcmSessionValueCodec(oldKey).encode("session-a", 0, value)

        assertFailsWith<UndecodableSessionValueException> { AesGcmSessionValueCodec(newKey).decode("session-a", 0, stored) }
    }

    // --- Keys ---

    // An even length that is not 64 parses as hex, so only the length check refuses it. 32 and 48 hex characters
    // would give AES-128 and AES-192.

    @Test
    fun `a key of 32 hex characters is refused`() {
        assertFailsWith<IllegalArgumentException> { SessionEncryptionKey.parse("a".repeat(32)) }
    }

    @Test
    fun `a key of 48 hex characters is refused`() {
        assertFailsWith<IllegalArgumentException> { SessionEncryptionKey.parse("a".repeat(48)) }
    }

    @Test
    fun `a key of 66 hex characters is refused`() {
        assertFailsWith<IllegalArgumentException> { SessionEncryptionKey.parse("a".repeat(66)) }
    }

    @Test
    fun `a key with a character that is not hex is refused`() {
        assertFailsWith<IllegalArgumentException> { SessionEncryptionKey.parse("g" + "a".repeat(63)) }
    }

    /** HexFormat's own error quotes the character that is not hex. The check before it quotes none. */
    @Test
    fun `the error for a key that is not hex quotes none of its characters`() {
        val error = assertFailsWith<IllegalArgumentException> { SessionEncryptionKey.parse("z" + "a".repeat(63)) }

        assertFalse("z" in error.message.orEmpty())
    }

    @Test
    fun `an uppercase hex key is accepted`() {
        val stored = AesGcmSessionValueCodec(SessionEncryptionKey.parse(oldKeyHex.uppercase())).encode("session-a", 0, value)

        assertContentEquals(value, codec.decode("session-a", 0, stored))
    }

    @Test
    fun `fallback keys are comma-separated, and blank entries are skipped`() {
        assertEquals(2, SessionEncryptionKey.parseList(" $oldKeyHex, ,$newKeyHex ,").size)
    }

    @Test
    fun `an empty fallback list holds no key`() {
        assertEquals(0, SessionEncryptionKey.parseList("").size)
    }

    @Test
    fun `a malformed fallback key is refused`() {
        assertFailsWith<IllegalArgumentException> { SessionEncryptionKey.parseList("$oldKeyHex,${newKeyHex.drop(1)}") }
    }

    @Test
    fun `a key prints as redacted`() {
        assertEquals("[REDACTED]", oldKey.toString())
    }

    // --- The JVM ---

    @Test
    fun `a JVM that cannot run the cipher fails when the codec is built`() {
        assertFailsWith<IllegalStateException> { AesGcmSessionValueCodec(oldKey, emptyList(), "AES/GCM/NoSuchPadding") }
    }

    @Test
    fun `a refused key is never quoted in the error`() {
        val almostKey = oldKeyHex.dropLast(1)
        val error = assertFailsWith<IllegalArgumentException> { SessionEncryptionKey.parseList("$newKeyHex,$almostKey") }

        assertFalse(almostKey in error.stackTraceToString())
    }
}
