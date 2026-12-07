@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.objects.handover

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborObjectAsArray

/**
 * Input to the handover hash for the redirect flow in [OpenID4VP 1.0, Appendix B.2.6.1](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#appendix-B.2.6.1).
 *
 * @constructor Use the actual request values and selected response encryption key. Hash the encoded CBOR
 *   array with SHA-256.
 */
@Serializable
@CborObjectAsArray
data class OpenID4VPHandoverInfo(
    /** Client identifier from the authorization request, including any identifier prefix. */
    val clientId: String,

    /** Nonce supplied in this authorization request. */
    val nonce: String,
    /**
     * Raw SHA-256 JWK thumbprint of the selected response encryption key. Use null for an unencrypted
     * response.
     */
    @ByteString
    val jwkThumbprint: ByteArray?, // Null if response is not encrypted
    /**
     * Response destination for the selected mode. Use the value required by the profile even though the
     * model permits null.
     */
    val responseUri: String?
) : BaseHandoverInfo {
    /** Compares all request fields and the optional thumbprint by content. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpenID4VPHandoverInfo) return false

        if (clientId != other.clientId) return false
        if (nonce != other.nonce) return false
        if (jwkThumbprint != null) {
            if (other.jwkThumbprint == null) return false
            if (!jwkThumbprint.contentEquals(other.jwkThumbprint)) return false
        } else if (other.jwkThumbprint != null) return false
        if (responseUri != other.responseUri) return false

        return true
    }

    /** Includes the request fields and thumbprint bytes. Keep the array unchanged. */
    override fun hashCode(): Int {
        var result = clientId.hashCode()
        result = 31 * result + nonce.hashCode()
        result = 31 * result + (jwkThumbprint?.contentHashCode() ?: 0)
        result = 31 * result + (responseUri?.hashCode() ?: 0)
        return result
    }
}
