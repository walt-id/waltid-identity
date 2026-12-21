package id.walt.crypto2.serialization

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.io.encoding.Base64

/**
 * Immutable byte sequence with content equality. String conversion reports only its size.
 *
 * @constructor Copy the supplied bytes so subsequent changes to the source array cannot affect this value.
 */
@Serializable(with = BinaryDataSerializer::class)
class BinaryData(bytes: ByteArray) {
    private val value = bytes.copyOf()

    /** Number of bytes. */
    val size: Int
        get() = value.size

    /** Returns a fresh copy. Treat it as sensitive when it holds key material. */
    fun toByteArray(): ByteArray = value.copyOf()

    /** Compares contents byte for byte. No constant-time guarantee. */
    override fun equals(other: Any?): Boolean = other is BinaryData && value.contentEquals(other.value)

    /** Content-based hash for collections. */
    override fun hashCode(): Int = value.contentHashCode()

    /** Returns the byte count without printing the contents. */
    override fun toString(): String = "BinaryData(${value.size} bytes)"
}

/** Encodes bytes as unpadded base64url. This encoding provides no confidentiality. */
object BinaryDataSerializer : KSerializer<BinaryData> {
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    /** A single string on the wire. */
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("id.walt.crypto2.serialization.BinaryData", PrimitiveKind.STRING)

    /** Writes the bytes as one unpadded base64url string. */
    override fun serialize(encoder: Encoder, value: BinaryData) {
        encoder.encodeString(base64Url.encode(value.toByteArray()))
    }

    /** Decodes a base64url string with optional padding. Malformed input can throw. */
    override fun deserialize(decoder: Decoder): BinaryData = BinaryData(base64Url.decode(decoder.decodeString()))
}
