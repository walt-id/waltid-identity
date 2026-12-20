package id.walt.mdoc.objects

import id.walt.cose.CoseSign1
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.document.DeviceAuth
import id.walt.mdoc.objects.elements.DeviceNameSpaces
import id.walt.mdoc.objects.elements.DeviceSignedItem
import id.walt.mdoc.objects.elements.DeviceSignedItemList
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ValueTags

/**
 * Device-authenticated portion of a response under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) §8.3.2.1.2.3.
 *
 * @constructor Pair the exact namespaces covered by the proof with a signature or MAC. Construction
 *   performs no verification.
 */
@OptIn(ExperimentalUnsignedTypes::class, ExperimentalSerializationApi::class)
@Serializable
data class DeviceSigned(
    /**
     * Tag-24 byte string containing the device namespace map. The map may be empty even when a session
     * proof is required.
     */
    @SerialName("nameSpaces")
    @ValueTags(24U)
    val namespaces: ByteStringWrapper<DeviceNameSpaces>,

    /** Signature or MAC binding the encoded namespaces and document type to the session. */
    @SerialName("deviceAuth")
    val deviceAuth: DeviceAuth
) {

    /** Builds the signature form from grouped device items. */
    companion object {
        /**
         * Wraps the supplied items with an existing COSE_Sign1 proof. Ensure the signature covers this
         * namespace encoding. Use the constructor directly for a MAC.
         */
        fun fromDeviceSignedItems(
            namespacedItems: Map<String, List<DeviceSignedItem>>,
            deviceAuth: CoseSign1, // ByteArray
        ): DeviceSigned = DeviceSigned(
            namespaces = ByteStringWrapper(DeviceNameSpaces(namespacedItems.map { (namespace, value) ->
                namespace to DeviceSignedItemList(value)
            }.toMap())),
            deviceAuth = DeviceAuth(deviceAuth),
        )
    }
}
