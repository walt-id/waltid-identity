package id.walt.mdoc.objects.elements

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Encodes and decodes issuer item arrays by namespace. Use this stateless entry point for a complete map.
 * Each operation gets its own helper to carry the namespace from the key to the value.
 */
object NamespacedIssuerSignedListSerializer : KSerializer<Map<String, IssuerSignedList>> {
    private val mapSerializer = MapSerializer(String.serializer(), object : IssuerSignedListSerializer("") {})

    /** Describes a map keyed by namespace strings. */
    override val descriptor = mapSerializer.descriptor

    /** Reads each namespace before decoding its issuer item arrays. */
    override fun deserialize(decoder: Decoder): Map<String, IssuerSignedList> = NamespacedMapEntryDeserializer().let {
        MapSerializer(it.namespaceSerializer, it.itemSerializer).deserialize(decoder)
    }

    /**
     * Mutable state for one traversal of the namespace map. Process a key before its value. Use a separate
     * instance for each traversal.
     *
     * @constructor Starts without a current namespace. The key serializer sets it on the first entry.
     */
    class NamespacedMapEntryDeserializer {
        /** Most recently processed namespace. Reading before a key has been set throws. */
        lateinit var key: String

        /** Reads or writes the namespace and records it for the following value. */
        val namespaceSerializer = NamespaceSerializer()
        /** Processes the value under the most recently recorded namespace. */
        val itemSerializer = IssuerSignedListSerializer()

        /** Text key codec bound to the current map traversal. */
        inner class NamespaceSerializer internal constructor() : KSerializer<String> {
            /** The namespace key is a text string. */
            override val descriptor = PrimitiveSerialDescriptor("ISO namespace", PrimitiveKind.STRING)

            /** Reads the namespace and records it for the next value. */
            override fun deserialize(decoder: Decoder): String = decoder.decodeString().apply { key = this }

            /** Writes the namespace and records it for the next value. */
            override fun serialize(encoder: Encoder, value: String) {
                encoder.encodeString(value).also { key = value }
            }
        }

        /**
         * Value codec bound to the most recently processed namespace. Use it only after processing the
         * corresponding key.
         */
        inner class IssuerSignedListSerializer internal constructor() : KSerializer<IssuerSignedList> {
            /** Forwards the enclosing namespace map descriptor. */
            override val descriptor = mapSerializer.descriptor

            /** Decodes the current namespace’s items and retains the inner CBOR bytes for digest checks. */
            override fun deserialize(decoder: Decoder): IssuerSignedList =
                decoder.decodeSerializableValue(IssuerSignedListSerializer(key))

            /** Delegates encoding to the item codec for the current namespace. */
            override fun serialize(encoder: Encoder, value: IssuerSignedList) {
                encoder.encodeSerializableValue(IssuerSignedListSerializer(key), value)
            }
        }
    }

    /** Writes each namespace before encoding its issuer item arrays. */
    override fun serialize(encoder: Encoder, value: Map<String, IssuerSignedList>) =
        NamespacedMapEntryDeserializer().let {
            MapSerializer(it.namespaceSerializer, it.itemSerializer).serialize(encoder, value)
        }
}
