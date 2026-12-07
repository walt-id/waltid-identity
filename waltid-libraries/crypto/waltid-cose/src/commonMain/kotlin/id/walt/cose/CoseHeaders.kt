@file:OptIn(ExperimentalUnsignedTypes::class)

package id.walt.cose

import kotlin.ExperimentalUnsignedTypes
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ByteArraySerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.cbor.*
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Supported [COSE headers](https://www.iana.org/assignments/cose/cose.xhtml#header-parameters).
 * Only the protected header bytes participate in the signature or MAC. Verify certificate
 * paths and critical parameters under the applicable profile.
 *
 * @constructor Supply the headers for one bucket. Null fields are omitted. Keep declarations
 * in label order for this encoder's deterministic output.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class CoseHeaders(
    /** 1: Cryptographic algorithm to use */
    @CborLabel(1) @SerialName("alg") val algorithm: Int? = null,
    /** 2: Critical headers to be understood */
    @CborLabel(2) @SerialName("crit") val criticalHeaders: List<Int>? = null,
    /** 3: Content type of the payload */
    @CborLabel(3) @SerialName("content type") val contentType: CoseContentType? = null,
    /** 4: Key identifier — per RFC 8152 §3.1, kid is application-defined; in practice it may
     *  be a byte string (canonical) or a text string (e.g. a UUID). Both are supported here. */
    @CborLabel(4) @SerialName("kid") @Serializable(CoseKidSerializer::class) val kid: ByteArray? = null,
    /** 5: Full Initialization Vector */
    @CborLabel(5) @SerialName("IV") @ByteString val iv: ByteArray? = null,
    /** 6: Partial Initialization Vector */
    @CborLabel(6) @SerialName("Partial IV") @ByteString val partialIv: ByteArray? = null,
    /** 10: Identifies the context for the key identifier (RFC 8613) */
    @CborLabel(10) @ByteString val kidContext: ByteArray? = null,
    /** 16: Content type of the complete COSE object (RFC 9596) */
    @CborLabel(16) @SerialName("typ") val type: CoseContentType? = null,
    /** Ordered X.509 certificate chain (label 33). Validate the chain against independent trust anchors. */
    @Serializable(CoseCertificateSerializer::class)
    @CborLabel(33) @SerialName("x5chain") val x5chain: List<CoseCertificate>? = null,
    /** 34: Hash of an X.509 certificate (RFC 9360): COSE_CertHash = [ hashAlg, hashValue ] */
    @Serializable(CoseCertHashSerializer::class)
    @CborLabel(34) @SerialName("x5t") val x5t: CoseCertHash? = null,
    /** 35: URI pointing to an X.509 certificate (RFC 9360) */
    @CborLabel(35) @SerialName("x5u") val x5u: String? = null,
) {
    /** Compares represented headers, including byte contents. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CoseHeaders) return false

        if (algorithm != other.algorithm) return false
        if (criticalHeaders != other.criticalHeaders) return false
        if (contentType != other.contentType) return false
        if (!kid.contentEquals(other.kid)) return false
        if (!iv.contentEquals(other.iv)) return false
        if (!partialIv.contentEquals(other.partialIv)) return false
        if (!kidContext.contentEquals(other.kidContext)) return false
        if (type != other.type) return false
        if (x5chain != other.x5chain) return false
        if (x5t != other.x5t) return false
        if (x5u != other.x5u) return false

        return true
    }

    /** Hashes header contents. Keep arrays unchanged while using headers as map keys. */
    override fun hashCode(): Int {
        var result = algorithm ?: 0
        result = 31 * result + (criticalHeaders?.hashCode() ?: 0)
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + (kid?.contentHashCode() ?: 0)
        result = 31 * result + (iv?.contentHashCode() ?: 0)
        result = 31 * result + (partialIv?.contentHashCode() ?: 0)
        result = 31 * result + (kidContext?.contentHashCode() ?: 0)
        result = 31 * result + (type?.hashCode() ?: 0)
        result = 31 * result + (x5chain?.hashCode() ?: 0)
        result = 31 * result + (x5t?.hashCode() ?: 0)
        result = 31 * result + (x5u?.hashCode() ?: 0)
        return result
    }
}


/**
 * Represents the COSE Content Type header, which can be an Int or a String.
 * This is used for both the 'content type' (3) and 'typ' (16) headers.
 */
@Serializable(with = CoseContentTypeSerializer::class)
sealed class CoseContentType {
    /**
     * Numeric representation of a COSE content type.
     *
     * @constructor Supply the integer identifier expected by the protocol.
     */
    data class AsInt(
        /** Content format number. */
        val value: Int,
    ) : CoseContentType()
    /**
     * Text representation of a COSE content type.
     *
     * @constructor Supply the media type expected by the protocol.
     */
    data class AsString(
        /** Content type text preserved as supplied. */
        val value: String,
    ) : CoseContentType()
}

/** Preserves the integer or text representation of a COSE content type. */
@OptIn(ExperimentalSerializationApi::class)
object CoseContentTypeSerializer : KSerializer<CoseContentType> {
    /** Serial descriptor for the content type. The CBOR value can be text or an integer. */
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("CoseContentType", PrimitiveKind.STRING)

    /** Writes the selected integer or text representation. */
    override fun serialize(encoder: Encoder, value: CoseContentType) {
        when (value) {
            is CoseContentType.AsInt -> encoder.encodeInt(value.value)
            is CoseContentType.AsString -> encoder.encodeString(value.value)
        }
    }

    /** Reads CBOR text or an integer. Other types fail decoding. */
    override fun deserialize(decoder: Decoder): CoseContentType {
        val element = decoder.decodeSerializableValue(CborElement.serializer())

        return when (element) {
            is CborString -> CoseContentType.AsString(element.value)
            is CborInteger -> CoseContentType.AsInt(element.long.toInt())
            else -> throw IllegalArgumentException("Expected string or int for content type, got ${element::class.simpleName}")
        }
    }
}

/**
 * Encoded X.509 certificate in a COSE header. Its presence alone conveys no trust.
 *
 * @constructor Pass DER certificate bytes. Preserve the original encoding.
 */
@OptIn(ExperimentalSerializationApi::class)
data class CoseCertificate(
    /** DER certificate bytes. Validate the certificate and its issuer before relying on it. */
    @ByteString val rawBytes: ByteArray
) {
    /** Includes the entire certificate in hexadecimal. Avoid logging identifying certificate data. */
    override fun toString(): String = "(hex) ${rawBytes.toHexString()}"

    // Override equals/hashCode for ByteArray comparison
    /** Compares the exact encoded certificate bytes. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false
        other as CoseCertificate
        return rawBytes.contentEquals(other.rawBytes)
    }

    /** Hashes the certificate bytes for collection lookup. */
    override fun hashCode(): Int {
        return rawBytes.contentHashCode()
    }
}

/** Encodes certificate lists for the [COSE X.509 headers](https://www.rfc-editor.org/rfc/rfc9360.html#section-2). */
@OptIn(ExperimentalSerializationApi::class)
object CoseCertificateSerializer : KSerializer<List<CoseCertificate>> {
    /** List descriptor. A single certificate can also appear as a byte string. */
    override val descriptor: SerialDescriptor =
        ListSerializer(ByteArraySerializer()).descriptor

    /** Writes one certificate as a byte string and other counts as a CBOR array in input order. */
    override fun serialize(encoder: Encoder, value: List<CoseCertificate>) {
        if (value.size == 1) {
            encoder.encodeSerializableValue(CborElement.serializer(), CborByteString(value.first().rawBytes))
        } else {
            val cborArray = CborArray(value.map { CborByteString(it.rawBytes) })
            encoder.encodeSerializableValue(CborElement.serializer(), cborArray)
        }
    }

    /** Reads a single certificate or an array of certificate byte strings. This step does not validate trust. */
    override fun deserialize(decoder: Decoder): List<CoseCertificate> {
        val element = decoder.decodeSerializableValue(CborElement.serializer())

        return when (element) {
            is CborArray -> element.map {
                require(it is CborByteString) { "x5chain array elements must be byte strings" }
                CoseCertificate(it.toByteArray())
            }

            is CborByteString -> listOf(CoseCertificate(element.toByteArray()))
            else -> throw IllegalArgumentException("Expected array or bytestring for x5chain, got ${element::class.simpleName}")
        }
    }
}

/**
 * COSE_CertHash for the `x5t` header parameter (RFC 9360 §2):
 * `COSE_CertHash = [ hashAlg: int / tstr, hashValue: bstr ]`.
 *
 * For ETSI TS 119 472-1 QEAA-6.6.2-03 / PuB-EAA-6.6.3-03 the digest algorithm SHALL be SHA-256,
 * whose COSE algorithm identifier is -16.
 *
 * @constructor Supply the numeric algorithm identifier and the digest of the DER certificate.
 */
@OptIn(ExperimentalSerializationApi::class)
data class CoseCertHash(
    /** COSE algorithm identifier of the hash (e.g. -16 for SHA-256). */
    val hashAlgorithm: Int,
    /** Binary certificate digest for comparison with the chosen certificate. Verify trust separately. */
    val hashValue: ByteArray
) {
    /** Compares the numeric algorithm and digest bytes. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CoseCertHash) return false
        return hashAlgorithm == other.hashAlgorithm && hashValue.contentEquals(other.hashValue)
    }

    /** Hashes the algorithm and digest bytes for collection lookup. */
    override fun hashCode(): Int = 31 * hashAlgorithm + hashValue.contentHashCode()

    /** Well-known certificate digest identifiers. */
    companion object {
        /** COSE algorithm identifier for SHA-256 (RFC 9360 / IANA COSE algorithms). */
        const val SHA_256: Int = -16
    }
}

/** Reads and writes certificate thumbprints with numeric COSE algorithm identifiers. */
@OptIn(ExperimentalSerializationApi::class)
object CoseCertHashSerializer : KSerializer<CoseCertHash> {
    /** Descriptor for the two-element certificate digest array. */
    override val descriptor: SerialDescriptor =
        ListSerializer(ByteArraySerializer()).descriptor

    /** Writes the numeric algorithm followed by the binary digest. */
    override fun serialize(encoder: Encoder, value: CoseCertHash) {
        val arr = CborArray(listOf(CborInteger(value.hashAlgorithm.toLong()), CborByteString(value.hashValue)))
        encoder.encodeSerializableValue(CborElement.serializer(), arr)
    }

    /** Reads the numeric algorithm and digest bytes. Unsupported array shapes or types can fail. */
    override fun deserialize(decoder: Decoder): CoseCertHash {
        val element = decoder.decodeSerializableValue(CborElement.serializer())
        require(element is CborArray && element.size == 2) { "x5t must be a 2-element [hashAlg, hashValue] array" }
        val alg = element[0]
        val hash = element[1]
        require(hash is CborByteString) { "x5t hashValue must be a byte string" }
        val algInt = when (alg) {
            is CborInteger -> alg.long.toInt()
            else -> throw IllegalArgumentException("x5t hashAlg must be an integer COSE algorithm identifier")
        }
        return CoseCertHash(algInt, hash.toByteArray())
    }
}

/**
 * Serializer for the COSE `kid` header parameter (label 4).
 * Per RFC 8152 §3.1, `kid` is application-defined and may be a byte string or a text string.
 * Both representations are handled: byte strings are returned as-is; text strings are
 * UTF-8 encoded to ByteArray so callers receive a consistent type.
 */
@OptIn(ExperimentalSerializationApi::class)
object CoseKidSerializer : KSerializer<ByteArray?> {
    /** Descriptor for the optional key identifier. */
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("CoseKid", PrimitiveKind.STRING)

    /** Writes a CBOR byte string, or null when absent. */
    override fun serialize(encoder: Encoder, value: ByteArray?) {
        if (value == null) encoder.encodeNull()
        else encoder.encodeSerializableValue(CborElement.serializer(), CborByteString(value))
    }

    /** Returns bytes directly, converts text to UTF-8 bytes and returns null for other CBOR types. */
    override fun deserialize(decoder: Decoder): ByteArray? {
        val element = decoder.decodeSerializableValue(CborElement.serializer())
        return when (element) {
            is CborByteString -> element.toByteArray()
            is CborString -> element.value.encodeToByteArray()
            else -> null
        }
    }
}
