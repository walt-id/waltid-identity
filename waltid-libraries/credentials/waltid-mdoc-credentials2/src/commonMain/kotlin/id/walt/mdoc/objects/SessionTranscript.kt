package id.walt.mdoc.objects

import id.walt.mdoc.objects.dcapi.DCAPIHandover
import id.walt.mdoc.objects.handover.NFCHandover
import id.walt.mdoc.objects.handover.OpenID4VPHandover
import id.walt.mdoc.objects.handover.isooid4vp.IsoOID4VPHandover
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.CborObjectAsArray
import kotlinx.serialization.cbor.CborTag.CBOR_ENCODED_DATA
import kotlinx.serialization.cbor.ValueTags

/**
 * Binds device authentication to the engagement and handover. Use the factory for the actual exchange. The
 * wire array has three positions for device engagement, reader key and handover. A route can require an
 * explicit null in one or more positions.
 *
 * See [nearby sharing](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing),
 * [OpenID4VP 1.0, Appendix B.2.6.1](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#appendix-B.2.6.1) and
 * [OpenID4VP 1.0, Appendix B.2.6.2](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#appendix-B.2.6.2).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@CborObjectAsArray
@ConsistentCopyVisibility
data class SessionTranscript private constructor(
    /**
     * Exact device engagement bytes for nearby retrieval. OpenID and Digital Credentials API handovers use
     * a null first slot.
     */
    @ByteString
    @ValueTags(CBOR_ENCODED_DATA)
    val deviceEngagementBytes: ByteArray? = null,

    /**
     * Exact reader key bytes for nearby retrieval, or encryption parameters after document encryption is
     * selected. Absent in remote handovers.
     */
    @ByteString
    @ValueTags(CBOR_ENCODED_DATA)
    val eReaderKeyBytes: ByteArray? = null,

    /**
     * Encoding helper. Null emits an explicit null slot for remote engagement or the trailing QR handover.
     * The numeric default is omitted on the wire.
     */
    val deviceEngagementBytesOid: Int? = 42,

    /**
     * Encoding helper. Null emits the absent reader key for remote handovers. The numeric default is
     * omitted on the wire.
     */
    val eReaderKeyBytesOid: Int? = 42,

    /** Legacy ISO OpenID handover with separate client and response URI hashes, or null on other routes. */
    val isooid4VPHandover: IsoOID4VPHandover? = null,
    /** OpenID4VP handover carrying the request binding hash, or null when another layout applies. */
    val oid4VPHandover: OpenID4VPHandover? = null,

    /** Exact NFC handover messages, or null for QR and remote routes. */
    val nfcHandover: NFCHandover? = null,
    /** Digital Credentials API handover when this transcript uses that representation, otherwise null. */
    val dcapiHandover: DCAPIHandover? = null,
) {
    init {
        // This check validates that only one type of handover is present, or none for QR.
        val handoverCount = listOfNotNull(isooid4VPHandover, oid4VPHandover, nfcHandover, dcapiHandover).size
        val isQrHandover = handoverCount == 0 && deviceEngagementBytes != null && eReaderKeyBytes != null

        // This check is for OID4VP/DCAPI where the first two elements are null
        val isOidOrDcApiHandover = handoverCount == 1 && deviceEngagementBytes == null && eReaderKeyBytes == null

        val isNfcHandover = handoverCount == 1 && nfcHandover != null && deviceEngagementBytes != null && eReaderKeyBytes != null

        require(isQrHandover || isOidOrDcApiHandover || isNfcHandover) {
            "Invalid SessionTranscript state. Use a factory method to construct."
        }
    }

    /**
     * Choose a factory that matches the handover. Keep all supplied message bytes unchanged until
     * authentication finishes.
     */
    companion object {

        /** Creates a SessionTranscript for an NFC Handover flow. */
        fun forNfc(
            deviceEngagementBytes: ByteArray,
            eReaderKeyBytes: ByteArray,
            nfcHandover: NFCHandover,
        ): SessionTranscript = SessionTranscript(
            deviceEngagementBytes = deviceEngagementBytes,
            eReaderKeyBytes = eReaderKeyBytes,
            nfcHandover = nfcHandover
        )

        /** Creates a SessionTranscript for the deprecated pre-OpenID4VP-1.0 ISO handover shape. */
        fun forIsoOpenId(
            handover: IsoOID4VPHandover,
        ): SessionTranscript = SessionTranscript(
            deviceEngagementBytesOid = null,
            eReaderKeyBytesOid = null,
            isooid4VPHandover = handover
        )

        /** Creates a SessionTranscript for an OID4VP Handover flow based on the final OID4VP 1.0 spec. */
        fun forOpenId(
            handover: OpenID4VPHandover,
        ): SessionTranscript = SessionTranscript(
            deviceEngagementBytesOid = null,
            eReaderKeyBytesOid = null,
            oid4VPHandover = handover
        )

        /** Creates a SessionTranscript for a DCAPI Handover flow. */
        fun forDcApi(
            handover: DCAPIHandover,
        ): SessionTranscript = SessionTranscript(
            deviceEngagementBytesOid = null,
            eReaderKeyBytesOid = null,
            dcapiHandover = handover
        )

        /** Creates a SessionTranscript for a QR Code Handover flow (where the Handover element is null). */
        fun forQr(
            deviceEngagementBytes: ByteArray,
            eReaderKeyBytes: ByteArray,
        ): SessionTranscript = SessionTranscript(
            deviceEngagementBytes = deviceEngagementBytes,
            eReaderKeyBytes = eReaderKeyBytes,
            deviceEngagementBytesOid = null
        )
    }

    /**
     * Replaces the second device-retrieval transcript element with exact EncryptionParameters bytes.
     * ISO document-response encryption uses this transcript for both HPKE info and mdoc authentication.
     */
    fun withDocumentEncryptionParameters(encryptionParametersBytes: ByteArray): SessionTranscript {
        require(encryptionParametersBytes.isNotEmpty()) { "EncryptionParameters bytes must not be empty" }
        val engagement = requireNotNull(deviceEngagementBytes) {
            "Document response encryption requires a device-retrieval session transcript"
        }
        return nfcHandover?.let {
            forNfc(engagement.copyOf(), encryptionParametersBytes.copyOf(), it)
        } ?: forQr(engagement.copyOf(), encryptionParametersBytes.copyOf())
    }

    /** Compares the handover, encoding markers and contents of both byte arrays. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SessionTranscript) return false

        if (deviceEngagementBytesOid != other.deviceEngagementBytesOid) return false
        if (eReaderKeyBytesOid != other.eReaderKeyBytesOid) return false
        if (!deviceEngagementBytes.contentEquals(other.deviceEngagementBytes)) return false
        if (!eReaderKeyBytes.contentEquals(other.eReaderKeyBytes)) return false
        if (isooid4VPHandover != other.isooid4VPHandover) return false
        if (oid4VPHandover != other.oid4VPHandover) return false
        if (nfcHandover != other.nfcHandover) return false
        if (dcapiHandover != other.dcapiHandover) return false

        return true
    }

    /** Includes the retained byte contents. Keep the arrays unchanged when using a transcript as a map key. */
    override fun hashCode(): Int {
        var result = deviceEngagementBytesOid ?: 0
        result = 31 * result + (eReaderKeyBytesOid ?: 0)
        result = 31 * result + (deviceEngagementBytes?.contentHashCode() ?: 0)
        result = 31 * result + (eReaderKeyBytes?.contentHashCode() ?: 0)
        result = 31 * result + (isooid4VPHandover?.hashCode() ?: 0)
        result = 31 * result + (oid4VPHandover?.hashCode() ?: 0)
        result = 31 * result + (nfcHandover?.hashCode() ?: 0)
        result = 31 * result + (dcapiHandover?.hashCode() ?: 0)
        return result
    }
}
