package id.walt.mdoc.objects.elements

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Encodes and decodes device elements by namespace. Use this stateless entry point for a complete map. Each
 * operation gets its own helper to carry the namespace from the key to the value.
 */
object NamespacedDeviceNameSpacesSerializer : KSerializer<DeviceNameSpaces> {

    /**
     * The descriptor is delegated to a standard MapSerializer, as the on-the-wire format is a map.
     */
    private val mapSerializer = MapSerializer(String.serializer(), object : DeviceSignedItemListSerializer("") {})

    /** Describes a map keyed by namespace strings. */
    override val descriptor = mapSerializer.descriptor

    /** Reads each namespace before decoding its device elements. */
    override fun deserialize(decoder: Decoder): DeviceNameSpaces =
        DeviceNameSpaces(NamespacedMapEntryDeserializer().let {
            MapSerializer(it.namespaceSerializer, it.itemSerializer).deserialize(decoder)
        })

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
        val itemSerializer = DeviceSignedItemListSerializer()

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
        inner class DeviceSignedItemListSerializer internal constructor() : KSerializer<DeviceSignedItemList> {
            /** Forwards the enclosing namespace map descriptor. */
            override val descriptor = mapSerializer.descriptor

            /** Decodes the current namespace’s items using its registered element codecs. */
            override fun deserialize(decoder: Decoder): DeviceSignedItemList =
                decoder.decodeSerializableValue(DeviceSignedItemListSerializer(key))

            /** Delegates encoding to the item codec for the current namespace. */
            override fun serialize(encoder: Encoder, value: DeviceSignedItemList) {
                encoder.encodeSerializableValue(DeviceSignedItemListSerializer(key), value)
            }
        }
    }

    /** Writes each namespace before encoding its device elements. */
    override fun serialize(encoder: Encoder, value: DeviceNameSpaces) =
        NamespacedMapEntryDeserializer().let {
            MapSerializer(it.namespaceSerializer, it.itemSerializer).serialize(encoder, value.entries)
        }
}
