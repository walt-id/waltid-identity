package id.walt.mdoc.objects.digest

import id.walt.cose.coseCompliantCbor
import id.walt.mdoc.crypto.MdocCrypto.digest
import id.walt.mdoc.objects.elements.IssuerSignedItem
import id.walt.mdoc.objects.wrapInCborTag
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ByteArraySerializer
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.encoding.*

/**
 * One digest entry under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) §§9.1.2.4–5. For
 * received items, retain the original inner encoding and use
 * [fromIssuerSignedItemBytes][ValueDigest.Companion.fromIssuerSignedItemBytes].
 *
 * @constructor Pair the item’s namespace-local digest ID with the hash of its tag-24 byte string. Keep the
 *   supplied array unchanged.
 */
data class ValueDigest(
    /** Unsigned digest ID. Its scope is a single namespace in this MSO. */
    val key: UInt,
    /** Digest bytes computed using the algorithm named in the MSO. */
    val value: ByteArray,
) {

    /** Compares the digest ID and the digest bytes by content. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as ValueDigest

        if (key != other.key) return false
        return value.contentEquals(other.value)
    }

    /** Uses the ID and byte contents. Mutating the digest can change the hash. */
    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + value.contentHashCode()
        return result
    }

    /** Computes digests for newly encoded items or for retained issuer bytes. */
    @OptIn(ExperimentalSerializationApi::class)
    companion object {
        /**
         * Encodes the item, wraps it as a tag-24 byte string and hashes it with the MSO algorithm. Use for
         * newly created items. The namespace selects the digest map and contributes no bytes to this hash.
         */
        fun fromIssuerSignedItem(item: IssuerSignedItem, namespace: String, digestAlgorithm: String): ValueDigest {
            // 1. Serialize the IssuerSignedItem to its canonical CBOR representation.
            val cborDataItem = coseCompliantCbor
                .encodeToByteArray(ByteArraySerializer(), item.serialize(namespace))

            // 2. Wrap the CBOR data in tag #24, as required for IssuerSignedItemBytes.
            val taggedBytes = cborDataItem.wrapInCborTag(24)

            // 3. Compute the digest using the specified algorithm.
            val digestValue = taggedBytes.digest(digestAlgorithm)

            return ValueDigest(item.digestId, digestValue)
        }

        /**
         * Factory method to create a [ValueDigest] from already-serialized `IssuerSignedItemBytes` content.
         *
         * Use this when you have the original on-the-wire encoding of the IssuerSignedItem (the bytes inside
         * the bstr/tag 24 wrapper). This avoids re-serializing the IssuerSignedItem which can differ between
         * issuers (e.g., different CBOR map key ordering) and would otherwise break digest verification.
         *
         * @param digestId The DigestID of the issuer-signed item.
         * @param issuerSignedItemBytesCbor The CBOR-encoded IssuerSignedItem (the inner bytes, not the outer bstr/tag).
         * @param digestAlgorithm The algorithm specified in the MSO (e.g., "SHA-256").
         */
        fun fromIssuerSignedItemBytes(
            digestId: UInt,
            issuerSignedItemBytesCbor: ByteArray,
            digestAlgorithm: String
        ): ValueDigest {
            // 1. Encode the CBOR bytes as a CBOR byte string (bstr).
            val cborBstr = coseCompliantCbor.encodeToByteArray(ByteArraySerializer(), issuerSignedItemBytesCbor)

            // 2. Wrap the bstr in tag #24, as required for IssuerSignedItemBytes.
            val taggedBytes = cborBstr.wrapInCborTag(24)

            // 3. Compute the digest using the specified algorithm.
            val digestValue = taggedBytes.digest(digestAlgorithm)

            return ValueDigest(digestId, digestValue)
        }

        private fun IssuerSignedItem.serialize(namespace: String): ByteArray =
            coseCompliantCbor.encodeToByteArray(IssuerSignedItem.serializer(), this)
    }
}

/**
 * The digest map for one namespace, exposed as a list for inspection.
 *
 * @constructor Supply one entry per digest ID. The enclosing MSO precheck rejects duplicate IDs.
 */
@Serializable(with = ValueDigestList.CborValueDigestListSerializer::class)
data class ValueDigestList(
    /** Digest ID and hash pairs for this namespace. Look up by ID independently of list order. */
    val entries: List<ValueDigest>
) {
    /** Default wire serializer for the integer-keyed CBOR digest map. */
    object CborValueDigestListSerializer : KSerializer<ValueDigestList> {

        /** Describes integer map keys and digest bytes. */
        @OptIn(ExperimentalSerializationApi::class)
        override val descriptor: SerialDescriptor = mapSerialDescriptor(
            //JsonBsonEncoder doesn't like the int value as map key
            //StreamingJsonEncoder seems to ignore this PrimitiveKind.INT and writes map key as String
            keyDescriptor = PrimitiveSerialDescriptor("key", PrimitiveKind.INT),
            valueDescriptor = listSerialDescriptor<Byte>(),
        )

        /**
         * Writes each digest ID through a signed 32-bit integer. Keep generated IDs within the nonnegative
         * signed range for unsigned wire keys.
         */
        override fun serialize(encoder: Encoder, value: ValueDigestList) {
            encoder.encodeStructure(descriptor) {
                var index = 0
                value.entries.forEach {
                    this.encodeIntElement(descriptor, index++, it.key.toInt())
                    this.encodeSerializableElement(descriptor, index++, ByteArraySerializer(), it.value)
                }
            }
        }

        /** Reads integer keys as unsigned IDs and preserves the entries for duplicate checks. */
        override fun deserialize(decoder: Decoder): ValueDigestList {
            val entries = mutableListOf<ValueDigest>()
            decoder.decodeStructure(descriptor) {
                var key = 0
                var value: ByteArray
                while (true) {
                    val index = decodeElementIndex(descriptor)
                    if (index == CompositeDecoder.DECODE_DONE) {
                        break
                    } else if (index % 2 == 0) {
                        key = decodeIntElement(descriptor, index)
                    } else if (index % 2 == 1) {
                        value = decodeSerializableElement(descriptor, index, ByteArraySerializer())
                        entries += ValueDigest(key.toUInt(), value)
                    }
                }
            }
            return ValueDigestList(entries)
        }
    }

    /**
     * Storage representation for JSON or BSON encoders that require string map keys. Use integer keys for
     * the CBOR MSO.
     */
    object ValueDigestListSerializer : KSerializer<ValueDigestList> {

        /** Describes textual map keys and digest bytes. */
        @OptIn(ExperimentalSerializationApi::class)
        override val descriptor: SerialDescriptor = mapSerialDescriptor(
            keyDescriptor = PrimitiveSerialDescriptor("key", PrimitiveKind.STRING),
            valueDescriptor = listSerialDescriptor<Byte>(),
        )

        /** Writes unsigned digest IDs as decimal text. */
        override fun serialize(encoder: Encoder, value: ValueDigestList) {
            encoder.encodeStructure(descriptor) {
                var index = 0
                value.entries.forEach {
                    this.encodeStringElement(descriptor, index++, it.key.toString())
                    this.encodeSerializableElement(descriptor, index++, ByteArraySerializer(), it.value)
                }
            }
        }

        /**
         * Parses each textual key through a signed 32-bit integer. Out-of-range text can fail even for a
         * value that fits an unsigned ID.
         */
        override fun deserialize(decoder: Decoder): ValueDigestList {
            val entries = mutableListOf<ValueDigest>()
            decoder.decodeStructure(descriptor) {
                var key = 0
                var value: ByteArray
                while (true) {
                    val index = decodeElementIndex(descriptor)
                    if (index == CompositeDecoder.DECODE_DONE) {
                        break
                    } else if (index % 2 == 0) {
                        key = decodeStringElement(descriptor, index).toInt()
                    } else if (index % 2 == 1) {
                        value = decodeSerializableElement(descriptor, index, ByteArraySerializer())
                        entries += ValueDigest(key.toUInt(), value)
                    }
                }
            }
            return ValueDigestList(entries)
        }
    }
}
