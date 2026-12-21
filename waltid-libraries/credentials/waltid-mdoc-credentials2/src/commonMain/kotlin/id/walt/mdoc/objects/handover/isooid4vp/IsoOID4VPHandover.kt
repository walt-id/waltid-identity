package id.walt.mdoc.objects.handover.isooid4vp

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborObjectAsArray

/**
 * Legacy handover from ISO/IEC TS 18013-7:2024 Annex B.4.4. Use [OpenID4VP 1.0, Appendix B.2.6.1](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#appendix-B.2.6.1) for the
 * final OpenID4VP handover.
 *
 * @constructor Supply separate hashes of the encoded client and response URI inputs together with the
 *   request nonce.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@CborObjectAsArray
@Deprecated("Legacy 18013-7 handling")
data class IsoOID4VPHandover(
    @ByteString
    /** [ClientIdToHash] SHA-256 hash */
    val clientIdHash: ByteArray,

    @ByteString
    /** [ResponseUriToHash] SHA-256 hash */
    val responseUriHash: ByteArray,

    /** The `nonce` Authorization Request parameter from the Authorization Request Object */
    val nonce: String
) {
    /** Compares both hashes by content and the request nonce by value. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IsoOID4VPHandover) return false

        if (!clientIdHash.contentEquals(other.clientIdHash)) return false
        if (!responseUriHash.contentEquals(other.responseUriHash)) return false
        if (nonce != other.nonce) return false

        return true
    }

    /** Uses both hash arrays and the nonce. Keep the arrays unchanged. */
    override fun hashCode(): Int {
        var result = clientIdHash.contentHashCode()
        result = 31 * result + responseUriHash.contentHashCode()
        result = 31 * result + nonce.hashCode()
        return result
    }
}
