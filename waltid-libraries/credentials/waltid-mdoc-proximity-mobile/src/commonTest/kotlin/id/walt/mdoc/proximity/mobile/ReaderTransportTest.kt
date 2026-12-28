@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity.mobile

import id.walt.mdoc.objects.engagement.BleCentralMode
import id.walt.mdoc.objects.engagement.BlePeripheralMode
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.proximity.MdocSessionHandover
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.proximity.ReaderSelectedTransportOffer
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ReaderTransportTest {
    // P-256 generator as a public COSE key. Noncanonical map ordering exercises byte preservation.
    private val security = "018201d818584ba401022001215820" +
        "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296225820" +
        "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
    private val engagement = ("a2" + security + "0063312e30").hexToByteArray()
    private val uuid = BleServiceUuid.parse("00112233-4455-6677-8899-aabbccddeeff")

    @Test
    fun malformedNfcReplyAndInterruptedTapHaveDifferentFailureCategories() = runTest {
        val malformed = assertFailsWith<ProximityException> {
            ReaderNfcHandover { byteArrayOf(0x01) }.read(true, false)
        }
        assertIs<ProximityError.Protocol>(malformed.error)
        val interrupted = assertFailsWith<ProximityException> {
            ReaderNfcHandover { error("Tag lost") }.read(true, false)
        }
        assertIs<ProximityError.Transport>(interrupted.error)
    }

    @Test
    fun onlyInitialSelectionMayRequestAnotherTap() = runTest {
        for (status in listOf("6985", "6a82")) {
            assertEquals(null, ReaderNfcHandover { status.hexToByteArray() }.readTap(true, false))
            var first = true
            val failure = assertFailsWith<ProximityException> {
                ReaderNfcHandover {
                    if (first) "9000".hexToByteArray().also { first = false } else status.hexToByteArray()
                }.readTap(true, false)
            }
            assertEquals("nfc_command_failed", failure.error.code)
        }
        assertEquals(null, ReaderNfcHandover { error("First field lost") }.readTap(true, false))
        assertFailsWith<ProximityException> { ReaderNfcHandover { byteArrayOf(0) }.readTap(true, false) }
    }

    @Test
    fun qrPreservesExactInputAndSelectsOneComplementaryRole() {
        val bytes = ("a3" + security + "0063312e300281830201a400f501f50a5000112233445566778899aabbccddeeff" +
            "0b50ffeeddccbbaa99887766554433221100").hexToByteArray()
        val input = ReaderEngagement.fromQr("mdoc:" + Base64.UrlSafe.encode(bytes).trimEnd('='))
        input.deviceEngagement.fill(0)
        assertContentEquals(bytes, input.deviceEngagement)
        assertEquals(MdocSessionHandover.Qr, input.handover)
        // Independent HMAC-SHA256 extract/expand over the tagged key, info BLEIdent.
        assertContentEquals("2ddf588dfd3c4749a1bec5dd61ae036a".hexToByteArray(), input.ident)
        assertEquals(ReaderEndpoint(BlePlatformRole.CENTRAL_CLIENT, uuid), input.endpoint(true, true))
        assertEquals(
            ReaderEndpoint(BlePlatformRole.PERIPHERAL_SERVER, BleServiceUuid.parse("ffeeddcc-bbaa-9988-7766-554433221100")),
            input.endpoint(false, true),
        )
    }

    @Test
    fun staticHandoverReadsTheEntireFileAndKeepsSelectOnly() = runTest {
        val method = DeviceRetrievalMethod.Ble(peripheralMode = BlePeripheralMode(uuid.encoded().toByteArray()))
        val select = select(method, omitUuid = false)
        val completed = mutableListOf<NfcConnectionHandover>()
        val holder = NfcEngagementApduProcessor(NfcEngagementConfiguration.Static(select), onHandover = completed::add)
        val result = ReaderNfcHandover { holder.process(it) }.read(true, false)
        assertEquals(select, assertIs<NfcConnectionHandover.Static>(completed.single()).handoverSelect)
        assertEquals(MdocSessionHandover.NfcConnection(select), result.handover)
        assertContentEquals(engagement, result.deviceEngagement)
        assertEquals(ReaderEndpoint(BlePlatformRole.CENTRAL_CLIENT, uuid), result.endpoint(true, false))
        assertFailsWith<ProximityException> { result.endpoint(false, true) }
    }

    @Test
    fun negotiatedHandoverUsesReaderOwnedUuidAndBothExactMessages() = runTest {
        val completed = mutableListOf<NfcConnectionHandover>()
        lateinit var offered: BleServiceUuid
        val holder = NfcEngagementApduProcessor(
            NfcEngagementConfiguration.Negotiated { request ->
                val carrier = NfcHandoverCodec.validateRequest(request.toByteArray()).carriers.single()
                val method = assertIs<DeviceRetrievalMethod.Ble>(NfcMdocCarrierCodec.decode(carrier, NfcMdocActor.READER))
                offered = BleServiceUuid.fromBytes(requireNotNull(method.centralMode).uuid)
                NfcConnectionHandover.Negotiated(select(method, omitUuid = true), request)
            },
            onHandover = completed::add,
        )
        // Advertise a small Type 4 Tag buffer and one TNEP wait extension after each
        // completed write. Reject any command exceeding the advertised limits.
        var waiting = false
        val result = ReaderNfcHandover { bytes ->
            val command = NfcCommandApdu.decode(bytes)
            when (command.instruction.toInt()) {
                0xb0 -> {
                    val count = requireNotNull(command.expectedResponseDataLength)
                    require(count <= 32)
                    if (waiting) {
                        require(count == 2)
                        waiting = false
                        byteArrayOf(0, 0, 0x90.toByte(), 0)
                    } else {
                        holder.process(bytes).also { response ->
                            if (count == 15 && command.parameter2.toInt() == 0) {
                                response[3] = 0
                                response[4] = 32
                                response[5] = 0
                                response[6] = 32
                            }
                        }
                    }
                }
                0xd6 -> {
                    require(command.data.size <= 32)
                    waiting = command.parameter2.toInt() == 0 && command.data != ByteString(byteArrayOf(0, 0))
                    holder.process(bytes)
                }
                else -> holder.process(bytes)
            }
        }.read(false, true)
        val exact = assertIs<NfcConnectionHandover.Negotiated>(completed.single())
        assertEquals(MdocSessionHandover.NfcConnection(exact.handoverSelect, exact.handoverRequest), result.handover)
        assertEquals(ReaderEndpoint(BlePlatformRole.PERIPHERAL_SERVER, offered), result.endpoint(false, true))
    }

    @Test
    fun negotiatedDualRolePrefersReaderServiceAndStillAcceptsHolderService() = runTest {
        for (holderHosts in listOf(false, true)) {
            val holder = NfcEngagementApduProcessor(NfcEngagementConfiguration.Negotiated { request ->
                val offers = NfcHandoverCodec.validateRequest(request.toByteArray()).carriers
                    .map(NfcMdocCarrierCodec::decodeReaderOffer)
                assertEquals(2, offers.size)
                val first = assertIs<ReaderSelectedTransportOffer.Method>(offers.first())
                val readerService = assertIs<DeviceRetrievalMethod.Ble>(first.value)
                requireNotNull(readerService.centralMode)
                assertEquals(ReaderSelectedTransportOffer.BlePeripheralServer, offers.last())
                val answer = if (holderHosts) {
                    select(DeviceRetrievalMethod.Ble(peripheralMode = BlePeripheralMode(uuid.encoded().toByteArray())), false)
                } else {
                    select(readerService, omitUuid = true)
                }
                NfcConnectionHandover.Negotiated(answer, request)
            })
            val engagement = ReaderNfcHandover { holder.process(it) }.read(true, true)
            val expected = if (holderHosts) BlePlatformRole.CENTRAL_CLIENT else BlePlatformRole.PERIPHERAL_SERVER
            assertEquals(expected, engagement.endpoint(true, true).role)
        }
    }

    @Test
    fun negotiatedSelectCannotSubstituteAnotherReaderEndpoint() = runTest {
        val holder = NfcEngagementApduProcessor(NfcEngagementConfiguration.Negotiated { request ->
            val answer = select(DeviceRetrievalMethod.Ble(centralMode = BleCentralMode(uuid.encoded().toByteArray())), omitUuid = false)
            NfcConnectionHandover.Negotiated(answer, request)
        })
        val failure = assertFailsWith<ProximityException> { ReaderNfcHandover { holder.process(it) }.read(false, true) }
        assertIs<ProximityError.Protocol>(failure.error)
    }

    @Test
    fun negotiatedSelectRejectsAnExtraNonBleAlternativeAndUnrequestedRole() = runTest {
        val method = DeviceRetrievalMethod.Ble(peripheralMode = BlePeripheralMode(uuid.encoded().toByteArray()))
        for ((extra, readerCentral) in listOf(true to true, false to false)) {
            val holder = NfcEngagementApduProcessor(NfcEngagementConfiguration.Negotiated { request ->
                NfcConnectionHandover.Negotiated(select(method, omitUuid = false, extraCarrier = extra), request)
            })
            val failure = assertFailsWith<ProximityException> { ReaderNfcHandover { holder.process(it) }.read(readerCentral, !readerCentral) }
            assertIs<ProximityError.Protocol>(failure.error)
        }
        val static = select(method, omitUuid = false, extraCarrier = true)
        val holder = NfcEngagementApduProcessor(NfcEngagementConfiguration.Static(static))
        assertEquals(1, ReaderNfcHandover { holder.process(it) }.read(true, false).methods.size)
    }

    @Test
    fun negotiatedCarrierMustReferenceTheDeviceEngagement() = runTest {
        val method = DeviceRetrievalMethod.Ble(peripheralMode = BlePeripheralMode(uuid.encoded().toByteArray()))
        val valid = NfcHandoverCodec.validateSelect(select(method, omitUuid = false).toByteArray())
        val resolved = valid.carriers.single()
        val device = resolved.auxiliaryRecords.single()
        val unreferenced = NfcHandoverCodec.encodeSelect(listOf(NfcHandoverCarrier(carrierRecord = resolved.carrierRecord)))
        val records = NdefMessage.decode(unreferenced).records + device
        val holder = NfcEngagementApduProcessor(NfcEngagementConfiguration.Negotiated { request ->
            NfcConnectionHandover.Negotiated(ByteString(NdefMessage(records).encode()), request)
        })
        assertIs<ProximityError.Protocol>(assertFailsWith<ProximityException> {
            ReaderNfcHandover { holder.process(it) }.read(true, false)
        }.error)
    }

    @Test
    fun serviceDiscoveryIgnoresOtherAdvertisedServiceUris() {
        val expected = NfcTnepCodec.ServiceParameters(0u, 1u, 512u)
        val service = NfcTnepCodec.serviceParameter(expected)
        val other = service.copy(payload = ByteString(service.payload.toByteArray().also { it[2] = 'x'.code.toByte() }))
        val records = NdefMessage.decode(NdefMessage(listOf(other, service)).encode()).records
        assertEquals(listOf(expected), records.mapNotNull(NfcTnepCodec::parseServiceParameter))
    }

    private fun select(method: DeviceRetrievalMethod.Ble, omitUuid: Boolean, extraCarrier: Boolean = false): ByteString {
        val record = NdefRecord(
            NdefTypeNameFormat.EXTERNAL,
            ByteString("iso.org:18013:deviceengagement".encodeToByteArray()),
            ByteString("mdoc".encodeToByteArray()),
            ByteString(engagement),
        )
        val carrier = NfcMdocCarrierCodec.encode(method, ByteString(byteArrayOf(48)), listOf(record), NfcMdocActor.HOLDER, omitUuid)
        val alternatives = buildList {
            add(carrier)
            if (extraCarrier) add(carrier.copy(carrierRecord = carrier.carrierRecord.copy(
                type = ByteString("application/example".encodeToByteArray()), identifier = ByteString(byteArrayOf(49)),
            )))
        }
        return ByteString(NfcHandoverCodec.encodeSelect(alternatives))
    }
}
