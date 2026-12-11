@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.encoding

import id.walt.cose.coseCompliantCbor
import id.walt.crypto.utils.Base64Utils.base64UrlDecode
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ByteArraySerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.CborDecoder
import kotlinx.serialization.cbor.CborEncoder
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.listSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

sealed class TemplateSerializer<T>(serialName: String = "") : KSerializer<T> {
    protected val realSerialName =
        serialName.ifEmpty {
            this::class.simpleName
                ?: throw IllegalArgumentException("Anonymous classes must specify a serialName explicitly")
        }
}

open class TransformingSerializerTemplate<ValueT, EncodedT>
    (
    private val parent: KSerializer<EncodedT>, private val encodeAs: (ValueT) -> EncodedT,
    private val decodeAs: (EncodedT) -> ValueT, serialName: String = ""
) : TemplateSerializer<ValueT>(serialName) {

    override val descriptor: SerialDescriptor =
        when (val kind = parent.descriptor.kind) {
            is PrimitiveKind -> PrimitiveSerialDescriptor(realSerialName, kind)
            else -> SerialDescriptor(realSerialName, parent.descriptor)
        }

    override fun serialize(encoder: Encoder, value: ValueT) {
        val v = try {
            encodeAs(value)
        } catch (x: Throwable) {
            throw SerializationException("Encoding failed", x)
        }
        encoder.encodeSerializableValue(parent, v)
    }

    override fun deserialize(decoder: Decoder): ValueT {
        val v = decoder.decodeSerializableValue(parent)
        try {
            return decodeAs(v)
        } catch (x: Throwable) {
            throw SerializationException("Decoding failed", x)
        }
    }
}

/**
 * Serializes [ByteArray] values as base64url strings in text formats and as native byte strings in CBOR.
 */
object ByteArrayBase64UrlSerializer : TransformingSerializerTemplate<ByteArray, String>(
    String.serializer(), { it.encodeToBase64Url() }, { it.base64UrlDecode() }
) {
    override fun serialize(encoder: Encoder, value: ByteArray) {
        if (encoder is CborEncoder) {
            encoder.encodeSerializableValue(ByteArraySerializer(), value)
        } else {
            encoder.encodeString(value.encodeToBase64Url())
        }
    }

    override fun deserialize(decoder: Decoder): ByteArray =
        if (decoder is CborDecoder) {
            decoder.decodeSerializableValue(ByteArraySerializer())
        } else {
            decoder.decodeString().base64UrlDecode()
        }
}

sealed class ListSerializerTemplate<ValueT>(
    using: KSerializer<ValueT>, serialName: String = ""
) : TemplateSerializer<List<ValueT>>(serialName) {

    override val descriptor: SerialDescriptor =
        SerialDescriptor(realSerialName, listSerialDescriptor(using.descriptor))

    private val realSerializer = ListSerializer(using)
    override fun serialize(encoder: Encoder, value: List<ValueT>) =
        encoder.encodeSerializableValue(realSerializer, value)

    override fun deserialize(decoder: Decoder): List<ValueT> =
        decoder.decodeSerializableValue(realSerializer)

}

/**
 * Pairs an item with its inner CBOR encoding. The serializer reuses nonempty bytes to preserve the exact
 * input for digest or transcript checks. Equality compares decoded values only.
 *
 * @constructor Supply matching bytes when retaining received data. An empty array lets the serializer
 *   encode the value. The wrapper keeps the supplied references.
 */
@Serializable(with = ByteStringWrapperSerializer::class)
class ByteStringWrapper<T>(
    /** Decoded item. Changing it does not update any retained bytes. */
    val value: T,
    /**
     * Inner CBOR bytes, without the enclosing byte string or tag. Keep the array unchanged. Nonempty bytes
     * take precedence when encoding.
     */
    val serialized: ByteArray = byteArrayOf()
) {
    /**
     * Compares the decoded values using their own equality rules. Two equal wrappers can carry different
     * encodings.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as ByteStringWrapper<*>

        return value == other.value
    }

    /** Uses the decoded value alone. Compare retained bytes explicitly for cryptographic checks. */
    override fun hashCode(): Int {
        return value?.hashCode() ?: 0
    }

    /**
     * Includes the decoded value and all retained bytes. Keep this representation out of logs containing
     * real credentials.
     */
    override fun toString(): String {
        return "ByteStringWrapper(value=$value, serialized=${serialized.contentToString()})"
    }
}

/**
 * Pairs a decoded value with an immutable snapshot of the exact top-level CBOR bytes it came from.
 *
 * Exact bytes participate in equality because protocol transcripts and signatures can distinguish
 * semantically equivalent CBOR encodings. The byte array is never exposed without a defensive copy.
 */
class ExactCbor<T> private constructor(
    /** Decoded value supplied by the caller. Only the encoded bytes are defensively copied. */
    val value: T,
    bytes: ByteArray,
) {
    private val encodedBytes = bytes.copyOf()

    /** Number of bytes in the retained CBOR encoding. */
    val size: Int
        get() = encodedBytes.size

    /** Returns an independent copy of the exact bytes for a transcript, digest or signature check. */
    fun encodedCopy(): ByteArray = encodedBytes.copyOf()

    /**
     * Requires equal values and identical encoded bytes. Equivalent CBOR objects can have different
     * encodings.
     */
    override fun equals(other: Any?): Boolean =
        other is ExactCbor<*> && value == other.value && encodedBytes.contentEquals(other.encodedBytes)

    /** Combines the decoded value hash with a content hash of the retained bytes. */
    override fun hashCode(): Int = 31 * (value?.hashCode() ?: 0) + encodedBytes.contentHashCode()

    /** Includes the decoded value and encoded length. The value can still contain sensitive data. */
    override fun toString(): String = "ExactCbor(value=$value, encodedSize=${encodedBytes.size})"

    /** Creates a snapshot from a value and the bytes supplied with it. */
    companion object {
        /**
         * Copies nonempty bytes without decoding them. The caller must keep the value consistent with those
         * bytes.
         */
        fun <T> of(value: T, bytes: ByteArray): ExactCbor<T> {
            require(bytes.isNotEmpty()) { "Exact CBOR bytes must not be empty" }
            return ExactCbor(value, bytes)
        }
    }
}

/**
 * Encodes one nested CBOR item as bytes. The enclosing field or collection supplies any [CBOR tag 24](https://www.rfc-editor.org/rfc/rfc8949.html#section-3.4.5.1).
 *
 * @constructor Supply the serializer for the item inside the byte string.
 */
@OptIn(ExperimentalSerializationApi::class)
class ByteStringWrapperSerializer<T>(private val dataSerializer: KSerializer<T>) :
    KSerializer<ByteStringWrapper<T>> {

    /** Forwards the inner serializer’s descriptor even though the outer representation carries bytes. */
    override val descriptor: SerialDescriptor = dataSerializer.descriptor

    /**
     * Writes retained bytes when available. Otherwise encodes the value using the active CBOR configuration
     * or the COSE configuration for another outer format.
     */
    override fun serialize(encoder: Encoder, value: ByteStringWrapper<T>) {
        val bytes = value.serialized.takeIf { it.isNotEmpty() }
            ?: (if (encoder is CborEncoder) encoder.cbor else coseCompliantCbor)
                .encodeToByteArray(dataSerializer, value.value)
        encoder.encodeSerializableValue(ByteArraySerializer(), bytes)
    }

    /** Reads bytes, decodes the inner item and retains the bytes alongside it. Invalid inner CBOR can throw. */
    override fun deserialize(decoder: Decoder): ByteStringWrapper<T> {
        val bytes = decoder.decodeSerializableValue(ByteArraySerializer())
        val value = (if (decoder is CborDecoder) decoder.cbor else coseCompliantCbor)
            .decodeFromByteArray(dataSerializer, bytes)
        return ByteStringWrapper(value, bytes)
    }
}
