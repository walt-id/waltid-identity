package id.walt.mdoc.objects.handover

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborObjectAsArray

/**
 * Raw NFC Forum connection handover messages bound into the session transcript under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html).
 *
 * @constructor Supply the exact nonempty select message. Negotiated handover also needs a nonempty request.
 *   Use null for static handover.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@CborObjectAsArray
data class NFCHandover(
    /** Handover Select Message (binary) */
    @ByteString
    val handoverSelect: ByteArray,

    /** Handover Request Message (binary) - null if NFC Static Handover was used */
    @ByteString
    val handoverRequest: ByteArray?
) : BaseHandoverInfo {
    init {
        require(handoverSelect.isNotEmpty()) { "NFC Handover Select message must not be empty" }
        require(handoverRequest == null || handoverRequest.isNotEmpty()) {
            "NFC Handover Request message must not be empty when present"
        }
    }
    /** Compares both messages by their byte contents. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NFCHandover) return false

        if (!handoverSelect.contentEquals(other.handoverSelect)) return false
        if (!handoverRequest.contentEquals(other.handoverRequest)) return false

        return true
    }

    /** Uses the message bytes. Mutating either array can change the hash. */
    override fun hashCode(): Int {
        var result = handoverSelect.contentHashCode()
        result = 31 * result + (handoverRequest?.contentHashCode() ?: 0)
        return result
    }
}
