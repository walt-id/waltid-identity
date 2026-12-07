package id.walt.wallet2.persistence.encryption

/**
 * Raw key material used to unlock one encrypted wallet database.
 *
 * Supply high-entropy bytes, for example 32 bytes from a cryptographically secure random source.
 * Android passes the bytes directly to SQLCipher. iOS uses their lowercase hexadecimal encoding.
 * Keep the same bytes for every open on that platform.
 *
 * @constructor Pair a stable identifier with nonempty secret bytes. The constructor copies the input.
 * @throws IllegalArgumentException if `material` is empty.
 */
public class DatabaseEncryptionKey(
    /** Stable key identifier. Keep the associated bytes available across opens. */
    public val keyId: String,
    material: ByteArray,
) {
    init {
        require(material.isNotEmpty()) { "Database encryption key material must not be empty" }
    }

    /**
     * A defensive copy of the raw SQLCipher key material. Keep it out of diagnostics.
     */
    public val material: ByteArray get() = materialBytes.copyOf()

    /**
     * Returns a new key value with optional replacements. Empty [material] is rejected.
     */
    public fun copy(
        keyId: String = this.keyId,
        material: ByteArray = this.material,
    ): DatabaseEncryptionKey = DatabaseEncryptionKey(keyId, material)

    /**
     * Destructures the key identifier.
     */
    public operator fun component1(): String = keyId

    /**
     * Destructures a defensive copy of the key material.
     */
    public operator fun component2(): ByteArray = material

    /**
     * Compares key identifiers and key bytes.
     */
    override fun equals(other: Any?): Boolean =
        other is DatabaseEncryptionKey &&
            keyId == other.keyId &&
            materialBytes.contentEquals(other.materialBytes)

    /**
     * Hashes the key identifier and key bytes.
     */
    override fun hashCode(): Int =
        31 * keyId.hashCode() + materialBytes.contentHashCode()

    /**
     * Formats the key without exposing raw key material.
     */
    override fun toString(): String =
        "DatabaseEncryptionKey(keyId=$keyId, material=<redacted>)"

    private val materialBytes: ByteArray = material.copyOf()
}
