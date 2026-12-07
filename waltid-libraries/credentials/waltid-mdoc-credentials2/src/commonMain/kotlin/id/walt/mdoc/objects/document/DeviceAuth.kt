package id.walt.mdoc.objects.document

import id.walt.cose.CoseMac0
import id.walt.cose.CoseSign1
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Device proof for a presentation under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html)
 * §9.1.3. Verify it against the session transcript, document type and exact device namespace encoding.
 *
 * @constructor Supply exactly one signature or MAC. An empty choice or both together throws.
 */
@Serializable
data class DeviceAuth(
    /** Device COSE_Sign1 proof, or null in MAC mode. */
    @SerialName("deviceSignature")
    val deviceSignature: CoseSign1? = null, // ByteArray
    /**
     * Device COSE_Mac0 proof, or null in signature mode. The reader also knows the shared authentication
     * key.
     */
    @SerialName("deviceMac")
    val deviceMac: CoseMac0? = null, // ByteArray
) {
    init {
        // Enforce the ISO/IEC 18013-5 rule that exactly one of the two fields must be present.
        require((deviceSignature == null) xor (deviceMac == null)) {
            "DeviceAuth must contain either a 'deviceSignature' or a 'deviceMac', but not both or neither."
        }
    }
}
