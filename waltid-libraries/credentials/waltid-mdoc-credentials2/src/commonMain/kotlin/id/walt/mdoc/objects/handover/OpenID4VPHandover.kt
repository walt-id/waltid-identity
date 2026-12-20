@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.objects.handover

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborObjectAsArray

/**
 * The handover portion of an OpenID4VP mdoc transcript. Follow [OpenID4VP 1.0, Appendix B.2.6.1](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#appendix-B.2.6.1) for
 * redirects or [OpenID4VP 1.0, Appendix B.2.6.2](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#appendix-B.2.6.2) for the
 * Digital Credentials API.
 *
 * @constructor Supply the protocol label and matching digest. Construction checks the label only.
 */
@Serializable
@CborObjectAsArray
data class OpenID4VPHandover(
    /** OpenID4VPHandover for redirects or OpenID4VPDCAPIHandover for Digital Credentials API invocation. */
    val identifier: String, // "OpenID4VPHandover"
    /** SHA-256 bytes of the corresponding CBOR handover information. Keep these bytes unchanged. */
    @ByteString
    val infoHash: ByteArray
) {
    init {
        // Enforce the constant value for the type identifier as per the specification.
        require(identifier in listOf("OpenID4VPHandover", "OpenID4VPDCAPIHandover")) {
            "The identifier for OpenID4VPHandover must be 'OpenID4VPHandover' or other valid identifier. Instead, was: $identifier"
        }
    }

    /** Compares the label and digest bytes. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpenID4VPHandover) return false

        if (identifier != other.identifier) return false
        if (!infoHash.contentEquals(other.infoHash)) return false

        return true
    }

    /** Combines the label with the digest contents. */
    override fun hashCode(): Int {
        var result = identifier.hashCode()
        result = 31 * result + infoHash.contentHashCode()
        return result
    }
}

