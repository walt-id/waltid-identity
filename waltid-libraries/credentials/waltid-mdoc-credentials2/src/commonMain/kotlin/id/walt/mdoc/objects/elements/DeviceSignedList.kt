package id.walt.mdoc.objects.elements

import id.walt.mdoc.objects.MdocsCborSerializer
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonObject

/**
 * Device-provided elements by namespace in the response defined by [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) §8.3.2.1.2.3.
 *
 * @constructor Group the elements the device is authorized to attest. The map can be empty for a proof with
 *   no device claims.
 */
@Serializable(with = NamespacedDeviceNameSpacesSerializer::class)
data class DeviceNameSpaces(
    /** Namespace identifiers and the items disclosed in each namespace. */
    val entries: Map<String, @Contextual DeviceSignedItemList>,
) {
    /**
     * Projects values into a JSON object grouped by namespace for display. Verify authentication with the
     * original CBOR bytes.
     */
    fun namespacesToJson() = buildJsonObject {
        entries.forEach { (namespace, deviceSignedList) ->
            putJsonObject(namespace) {
                deviceSignedList.entries.forEach { item: DeviceSignedItem ->
                    val serialized: JsonElement = MdocsCborSerializer.toJsonElement(namespace, item.key, item.value)

                    put(item.key, serialized)
                }

            }
        }
    }
}

/**
 * Elements from one device namespace. The CBOR representation is a map.
 *
 * @constructor Supply distinct element identifiers within this namespace.
 */
data class DeviceSignedItemList(
    /** Items to encode as identifier and value pairs in this namespace. */
    val entries: List<DeviceSignedItem>,
)

/**
 * One element authenticated by the device. Check the signed MSO for permission to attest this element.
 *
 * @constructor Supply the identifier and a value supported by its namespace serializer.
 */
data class DeviceSignedItem(
    /** Element identifier within the enclosing namespace. */
    val key: String,
    /**
     * Decoded element value. The runtime type depends on the namespace, identifier and available
     * serializers.
     */
    val value: Any,
) {

    /** Compares identifiers and values, including array contents. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceSignedItem) return false
        if (key != other.key) return false

        val otherValue = other.value
        return when (value) {
            is ByteArray -> otherValue is ByteArray && value.contentEquals(otherValue)
            is IntArray -> otherValue is IntArray && value.contentEquals(otherValue)
            is BooleanArray -> otherValue is BooleanArray && value.contentEquals(otherValue)
            is CharArray -> otherValue is CharArray && value.contentEquals(otherValue)
            is ShortArray -> otherValue is ShortArray && value.contentEquals(otherValue)
            is LongArray -> otherValue is LongArray && value.contentEquals(otherValue)
            is FloatArray -> otherValue is FloatArray && value.contentEquals(otherValue)
            is DoubleArray -> otherValue is DoubleArray && value.contentEquals(otherValue)
            is Array<*> -> otherValue is Array<*> && value.contentDeepEquals(otherValue)
            else -> value == otherValue
        }
    }

    /** Uses the identifier and value contents. Mutating an array can change the hash. */
    override fun hashCode(): Int {
        val valueHash = when (value) {
            is ByteArray -> value.contentHashCode()
            is IntArray -> value.contentHashCode()
            is BooleanArray -> value.contentHashCode()
            is CharArray -> value.contentHashCode()
            is ShortArray -> value.contentHashCode()
            is LongArray -> value.contentHashCode()
            is FloatArray -> value.contentHashCode()
            is DoubleArray -> value.contentHashCode()
            is Array<*> -> value.contentDeepHashCode()
            else -> value.hashCode()
        }
        return 31 * key.hashCode() + valueHash
    }
}
