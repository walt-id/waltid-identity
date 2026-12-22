package id.walt.mdoc.objects.dcapi

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborObjectAsArray

/**
 * Digital Credentials API handover for the authenticated session transcript.
 *
 * @constructor Match the label to the protocol and supply the SHA-256 digest of that protocol’s CBOR
 *   handover information.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@CborObjectAsArray
data class DCAPIHandover(
    /** Protocol label in the first position of the handover array. */
    val type: HandoverType,
    /**
     * SHA-256 bytes of the CBOR information selected by the label. Preserve the request inputs when
     * reconstructing the digest.
     */
    @ByteString
    val dcapiInfoHash: ByteArray,
) {

    /**
     * Defines the type of handover mechanism being used for a session transcript in an
     * over-the-internet flow.
     *
     * This corresponds to the first element in the Handover CBOR array.
     */
    @Suppress("EnumEntryName")
    @Serializable
    enum class HandoverType {
        /**
         * OpenID4VP through the Digital Credentials API. Hash the origin, nonce and optional key thumbprint
         * as specified by [OpenID4VP 1.0, Appendix B.2.6.2](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#appendix-B.2.6.2).
         */
        OpenID4VPDCAPIHandover,
        /** ISO/IEC TS 18013-7 Annex C. The wallet binds the supplied encryption information and origin. */
        dcapi
    }

    /** Compares the protocol label and digest bytes. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as DCAPIHandover

        if (type != other.type) return false
        if (!dcapiInfoHash.contentEquals(other.dcapiInfoHash)) return false

        return true
    }

    /** Uses the label and the digest contents. Keep the array unchanged. */
    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + dcapiInfoHash.contentHashCode()
        return result
    }

}
