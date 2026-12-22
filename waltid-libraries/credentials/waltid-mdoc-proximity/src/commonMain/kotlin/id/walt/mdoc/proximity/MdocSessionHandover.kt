package id.walt.mdoc.proximity

import kotlinx.io.bytestring.ByteString
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.handover.NFCHandover

/** Exact handover variant selected before session cryptography is established. */
sealed interface MdocSessionHandover {
    /** Bind the original encoded engagement and public reader key to this handover. Preserve byte identity. */
    fun createTranscript(deviceEngagementBytes: ByteString, eReaderKeyBytes: ByteString): SessionTranscript

    /** QR engagement uses the null handover value in the session transcript. */
    data object Qr : MdocSessionHandover {
        /** Build the QR transcript from the original encoded values. */
        override fun createTranscript(
            deviceEngagementBytes: ByteString,
            eReaderKeyBytes: ByteString,
        ): SessionTranscript = SessionTranscript.forQr(deviceEngagementBytes.toByteArray(), eReaderKeyBytes.toByteArray())
    }

    /**
     * Conventional static or negotiated NFC Connection Handover.
     *
     * @constructor Supply nonempty original handover bytes. Omit the request for static handover.
     */
    data class NfcConnection(
        /** Exact Handover Select bytes. */
        val handoverSelect: ByteString,
        /** Original Handover Request bytes for negotiated handover, otherwise null. */
        val handoverRequest: ByteString? = null,
    ) : MdocSessionHandover {
        init {
            require(handoverSelect.size > 0)
            require(handoverRequest == null || handoverRequest.size > 0)
        }

        /** Build the conventional NFC transcript with the exact select and optional request. */
        override fun createTranscript(
            deviceEngagementBytes: ByteString,
            eReaderKeyBytes: ByteString,
        ): SessionTranscript = SessionTranscript.forNfc(
            deviceEngagementBytes.toByteArray(),
            eReaderKeyBytes.toByteArray(),
            NFCHandover(handoverSelect.toByteArray(), handoverRequest?.toByteArray()),
        )
    }

    /**
     * Provisional NFCv2 exact handover, deliberately distinct from conventional NFC.
     *
     * @constructor Supply both nonempty handover messages from the same provisional NFCv2 exchange.
     */
    data class ProvisionalNfcV2(
        /** Exact Handover Select bytes. */
        val handoverSelect: ByteString,
        /** Exact Handover Request bytes, required for this route. */
        val handoverRequest: ByteString,
    ) : MdocSessionHandover {
        init {
            require(handoverSelect.size > 0)
            require(handoverRequest.size > 0)
        }

        /** Bind both original handover messages to the provisional NFCv2 transcript. */
        override fun createTranscript(
            deviceEngagementBytes: ByteString,
            eReaderKeyBytes: ByteString,
        ): SessionTranscript = SessionTranscript.forNfc(
            deviceEngagementBytes.toByteArray(),
            eReaderKeyBytes.toByteArray(),
            NFCHandover(handoverSelect.toByteArray(), handoverRequest.toByteArray()),
        )
    }
}
