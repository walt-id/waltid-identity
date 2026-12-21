package id.walt.mdoc.proximity.mobile

import kotlinx.io.bytestring.ByteString
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Readers such as Tap2iD Mobile select the NDEF application, drop the field for a few milliseconds
 * and reconnect for the real exchange. Until the reader commits to a handover, a field loss must
 * only reset the per-field state.
 */
class NfcFieldLossResumeTest {
    @Test
    fun `reader may drop the field after selecting the NDEF application and select again`() = runTest {
        val router = staticRouter()

        assertTrue(router.resumableAfterFieldLoss)
        assertStatus(NfcStatusWord.SUCCESS, router.process(READER_NDEF_SELECT))
        assertTrue(router.resumableAfterFieldLoss)

        assertTrue(router.tryResetAfterFieldLoss())

        assertStatus(NfcStatusWord.SUCCESS, router.process(READER_NDEF_SELECT))
        assertStatus(NfcStatusWord.SUCCESS, router.process(selectFile(CAPABILITY_CONTAINER_FILE_ID)))
    }

    @Test
    fun `a reset clears the selected file so the next field starts from application selection`() = runTest {
        val router = staticRouter()
        router.process(READER_NDEF_SELECT)
        router.process(selectFile(NDEF_FILE_ID))

        assertTrue(router.tryResetAfterFieldLoss())

        assertStatus(NfcStatusWord.CONDITIONS_NOT_SATISFIED, router.process(readBinary(0, 2)))
    }

    @Test
    fun `field loss after the static Handover Select was read in full ends the session`() = runTest {
        val handoverSelect = handoverMessage("Hs")
        val router = staticRouter(handoverSelect)
        router.process(READER_NDEF_SELECT)
        router.process(selectFile(NDEF_FILE_ID))
        assertStatus(NfcStatusWord.SUCCESS, router.process(readBinary(0, handoverSelect.size + 2)))

        assertFalse(router.resumableAfterFieldLoss)
        assertFalse(router.tryResetAfterFieldLoss())
        assertTrue(router.canCompleteHandoverOnFieldLoss())
        assertStatus(NfcStatusWord.SUCCESS, router.process(selectFile(CAPABILITY_CONTAINER_FILE_ID)))
        assertTrue(router.canCompleteHandoverOnFieldLoss())
        router.deactivate()
        assertFalse(router.canCompleteHandoverOnFieldLoss())
    }

    @Test
    fun `a negotiated handover requires the whole Handover Select before field loss is successful`() = runTest {
        val handoverSelect = handoverMessage("Hs")
        val router = NfcHostApduRouter(
            engagement = NfcEngagementApduProcessor(NfcEngagementConfiguration.Negotiated {
                NfcConnectionHandover.Negotiated(ByteString(handoverSelect), it)
            }),
            retrieval = null,
            nfcV2 = null,
        )
        router.process(READER_NDEF_SELECT)
        router.process(selectFile(NDEF_FILE_ID))
        assertStatus(NfcStatusWord.SUCCESS, router.process(updateBinary(0, withNlen(serviceSelect()))))
        assertTrue(router.resumableAfterFieldLoss, "Selecting the TNEP service is not yet a handover")

        assertStatus(NfcStatusWord.SUCCESS, router.process(updateBinary(0, withNlen(handoverMessage("Hr")))))

        assertFalse(router.resumableAfterFieldLoss)
        assertFalse(router.tryResetAfterFieldLoss())
        assertFalse(router.canCompleteHandoverOnFieldLoss())

        assertStatus(NfcStatusWord.SUCCESS, router.process(readBinary(0, 2)))
        assertStatus(NfcStatusWord.SUCCESS, router.process(readBinary(2, handoverSelect.size - 1)))
        assertFalse(router.canCompleteHandoverOnFieldLoss())
        val last = router.processForDelivery(readBinary(handoverSelect.size + 1, 1))
        assertStatus(NfcStatusWord.SUCCESS, last.bytes)
        assertFalse(router.canCompleteHandoverOnFieldLoss())
        last.delivered()
        assertTrue(router.canCompleteHandoverOnFieldLoss())
        assertStatus(NfcStatusWord.SUCCESS, router.process(selectFile(CAPABILITY_CONTAINER_FILE_ID)))
        assertTrue(router.canCompleteHandoverOnFieldLoss())
        assertStatus(NfcStatusWord.SUCCESS, router.process(READER_NDEF_SELECT))
        assertFalse(router.canCompleteHandoverOnFieldLoss())
    }

    @Test
    fun `reading another file cannot finish a partial Handover Select`() = runTest {
        val router = staticRouter()
        router.process(READER_NDEF_SELECT)
        router.process(selectFile(NDEF_FILE_ID))
        assertStatus(NfcStatusWord.SUCCESS, router.process(readBinary(0, 2)))
        assertStatus(NfcStatusWord.SUCCESS, router.process(selectFile(CAPABILITY_CONTAINER_FILE_ID)))
        assertStatus(NfcStatusWord.SUCCESS, router.process(readBinary(0, 15)))
        assertFalse(router.canCompleteHandoverOnFieldLoss())
    }

    @Test
    @OptIn(ExperimentalSerializationApi::class)
    fun `field loss after the retrieval application was selected ends the session`() = runTest {
        val router = NfcHostApduRouter(
            engagement = NfcEngagementApduProcessor(NfcEngagementConfiguration.Static(ByteString(handoverMessage("Hs")))),
            retrieval = NfcRetrievalApduProcessor(DeviceRetrievalMethod.Nfc(255u, 256u), 1024),
            nfcV2 = null,
        )
        assertStatus(
            NfcStatusWord.SUCCESS,
            router.process(NfcCommandApdu(0u, 0xa4u, 0x04u, 0x0cu, MdocNfcAid.DATA_TRANSFER).encode()),
        )

        assertFalse(router.resumableAfterFieldLoss)
        assertFalse(router.tryResetAfterFieldLoss())
    }

    @Test
    fun `a deactivated router cannot be resumed`() = runTest {
        val router = staticRouter()
        router.process(READER_NDEF_SELECT)

        router.deactivate()

        assertFalse(router.resumableAfterFieldLoss)
        assertFalse(router.tryResetAfterFieldLoss())
        assertStatus(NfcStatusWord.CONDITIONS_NOT_SATISFIED, router.process(READER_NDEF_SELECT))
    }

    @Test
    @OptIn(ExperimentalSerializationApi::class)
    fun `a router without the engagement application is never resumable`() = runTest {
        val router = NfcHostApduRouter(
            engagement = null,
            retrieval = NfcRetrievalApduProcessor(DeviceRetrievalMethod.Nfc(255u, 256u), 1024),
            nfcV2 = null,
        )

        assertFalse(router.resumableAfterFieldLoss)
        assertFalse(router.tryResetAfterFieldLoss())
    }

    private fun staticRouter(handoverSelect: ByteArray = handoverMessage("Hs")) = NfcHostApduRouter(
        engagement = NfcEngagementApduProcessor(NfcEngagementConfiguration.Static(ByteString(handoverSelect))),
        retrieval = null,
        nfcV2 = null,
    )

    private fun handoverMessage(type: String): ByteArray {
        val carrier = NfcHandoverCarrier(
            carrierRecord = NdefRecord(
                NdefTypeNameFormat.MIME_MEDIA,
                ByteString("application/example".encodeToByteArray()),
                ByteString("0".encodeToByteArray()),
                ByteString(byteArrayOf(1)),
            ),
        )
        return if (type == "Hs") NfcHandoverCodec.encodeSelect(listOf(carrier)) else NfcHandoverCodec.encodeRequest(listOf(carrier))
    }

    private fun serviceSelect(): ByteArray = NdefMessage(
        listOf(
            NdefRecord(
                NdefTypeNameFormat.WELL_KNOWN,
                ByteString("Ts".encodeToByteArray()),
                payload = ByteString(
                    byteArrayOf(NfcTnepCodec.CONNECTION_HANDOVER_SERVICE.length.toByte()) +
                        NfcTnepCodec.CONNECTION_HANDOVER_SERVICE.encodeToByteArray(),
                ),
            )
        )
    ).encode()

    private fun selectFile(identifier: Int): ByteArray = NfcCommandApdu(
        0u, 0xa4u, 0u, 0x0cu,
        ByteString(byteArrayOf((identifier ushr 8).toByte(), identifier.toByte())),
    ).encode()

    private fun readBinary(offset: Int, length: Int): ByteArray = NfcCommandApdu(
        0u, 0xb0u, (offset ushr 8).toUByte(), offset.toUByte(), expectedResponseDataLength = length,
    ).encode()

    private fun updateBinary(offset: Int, data: ByteArray): ByteArray = NfcCommandApdu(
        0u, 0xd6u, (offset ushr 8).toUByte(), offset.toUByte(), ByteString(data),
    ).encode()

    private fun withNlen(message: ByteArray): ByteArray =
        byteArrayOf((message.size ushr 8).toByte(), message.size.toByte()) + message

    private fun assertStatus(expected: UShort, encoded: ByteString) = assertStatus(expected, encoded.toByteArray())

    private fun assertStatus(expected: UShort, encoded: ByteArray) {
        assertEquals(expected, NfcResponseApdu.decode(encoded).statusWord)
    }

    private companion object {
        /** Exactly what Tap2iD Mobile sends: SELECT D2760000850101 with Le = 00. */
        val READER_NDEF_SELECT = "00a4040007d276000085010100".hexToByteArray()
        const val CAPABILITY_CONTAINER_FILE_ID = 0xe103
        const val NDEF_FILE_ID = 0xe104
    }
}
