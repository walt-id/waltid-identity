@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.objects.handover

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborObjectAsArray

/**
 * Input to the Digital Credentials API handover hash in [OpenID4VP 1.0, Appendix B.2.6.2](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#appendix-B.2.6.2).
 *
 * @constructor Use the platform-provided origin and request nonce. Hash the encoded CBOR array with
 *   SHA-256.
 */
@Serializable
@CborObjectAsArray
data class OpenID4VPDCAPIHandoverInfo(
    /** Serialized requester origin without the origin prefix. Obtain it from the calling platform. */
    val origin: String,

    /** Nonce from this authorization request. */
    val nonce: String,

    /**
     * Raw SHA-256 JWK thumbprint of the selected response encryption key. Use null for an unencrypted
     * response.
     */
    @ByteString
    val jwkThumbprint: ByteArray?
) : BaseHandoverInfo {
    /** Compares the origin, nonce and optional thumbprint bytes. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpenID4VPDCAPIHandoverInfo) return false

        if (origin != other.origin) return false
        if (nonce != other.nonce) return false
        if (!jwkThumbprint.contentEquals(other.jwkThumbprint)) return false

        return true
    }

    /** Includes the origin, nonce and thumbprint contents. Keep the array unchanged. */
    override fun hashCode(): Int {
        var result = origin.hashCode()
        result = 31 * result + nonce.hashCode()
        result = 31 * result + jwkThumbprint.contentHashCode()
        return result
    }
}
