package id.walt.wallet2.persistence.encryption

/**
 * Raw key material used to unlock one encrypted wallet database.
 *
 * Supply high-entropy bytes, for example 32 bytes from a cryptographically secure random source.
 * Android passes the bytes directly to SQLCipher. iOS uses their lowercase hexadecimal encoding.
 * Keep the same bytes for every open on that platform.
 *
 * @constructor Copies nonempty secret bytes.
 * @throws IllegalArgumentException if `material` is empty.
 */
public class DatabaseEncryptionKey(material: ByteArray) {
    init {
        require(material.isNotEmpty()) { "Database encryption key material must not be empty" }
    }

    private val materialBytes = material.copyOf()

    /** Returns a defensive copy of the raw SQLCipher key material. Keep it out of diagnostics. */
    public val material: ByteArray get() = materialBytes.copyOf()

    /** Compares the key bytes by content. */
    override fun equals(other: Any?): Boolean =
        other is DatabaseEncryptionKey && materialBytes.contentEquals(other.materialBytes)

    /** Hashes the key bytes by content. */
    override fun hashCode(): Int = materialBytes.contentHashCode()

    /** Redacts the key material. */
    override fun toString(): String = "DatabaseEncryptionKey(material=<redacted>)"
}
