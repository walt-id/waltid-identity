@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity.mobile

import id.walt.mdoc.objects.engagement.BleCentralMode
import id.walt.mdoc.objects.engagement.BlePeripheralMode
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.proximity.MdocSessionHandover
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.io.bytestring.ByteString
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.uuid.Uuid

/** A single NFC Forum Type 4 Tag transaction. The selected transport survives field loss. */
internal class ReaderNfcHandover(private val exchange: suspend (ByteArray) -> ByteArray) {
    private var selected = false
    private var readLimit = 15
    private var writeLimit = 0
    private var fileSize = 0

    // Android may need a field just to choose a wallet, unlock it and arm HCE.
    // Retry only before NDEF selection. Never replay a partially completed handover.
    suspend fun readTap(central: Boolean, peripheral: Boolean): ReaderEngagement? = try {
        read(central, peripheral)
    } catch (failure: ProximityException) {
        if (!selected && failure.error.code in setOf("nfc_interrupted", "nfc_wallet_not_ready")) null
        else throw failure
    }

    suspend fun read(central: Boolean, peripheral: Boolean): ReaderEngagement {
        readerRoles(central, peripheral)
        return try {
            handover(central, peripheral)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ProximityException) {
            throw failure
        } catch (failure: Exception) {
            throw ProximityException(ProximityError.Protocol("invalid_handover", "Invalid NFC handover"), failure)
        }
    }

    private suspend fun handover(central: Boolean, peripheral: Boolean): ReaderEngagement {
        send(NfcCommandApdu(0u, 0xa4u, 4u, 0u, MdocNfcAid.NDEF_APPLICATION, 256))
        selected = true
        select(0xe103)
        val cc = readBinary(0, 15)
        require(cc.short(0) >= 15 && cc[2].toInt() ushr 4 == 2 && cc[7].toInt() == 4 && cc[8].toInt() == 6)
        require(cc[13].toInt() == 0)
        readLimit = minOf(240, cc.short(3))
        writeLimit = minOf(240, cc.short(5))
        fileSize = minOf(0x7fff, cc.short(11))
        require(readLimit >= 2 && fileSize > 2)
        select(cc.short(9))

        val first = readMessage()
        val services = NdefMessage.decode(first).records.mapNotNull(NfcTnepCodec::parseServiceParameter)
        if (services.isEmpty()) return parseSelect(first, null, null)
        val service = services.single()
        require(cc[14].toInt() == 0 && writeLimit >= 2)
        val name = NfcTnepCodec.CONNECTION_HANDOVER_SERVICE.encodeToByteArray()
        val selectService = NdefRecord(
            NdefTypeNameFormat.WELL_KNOWN, text("Ts"), payload = ByteString(byteArrayOf(name.size.toByte()) + name),
        )
        val status = transact(NdefMessage(listOf(selectService)).encode(), service)
        require(NfcTnepCodec.parseStatus(NdefMessage.decode(status).records.single()) == 0.toUByte())
        val readerUuid = Uuid.random().toByteArray()
        val request = request(central, peripheral, readerUuid)
        val selected = transact(request, service)
        return parseSelect(selected, request, readerUuid).also { engagement ->
            require(engagement.methods.size == 1)
            val method = engagement.methods.single()
            require((method.centralMode == null) xor (method.peripheralMode == null))
            method.centralMode?.let { require(peripheral && it.uuid.contentEquals(readerUuid)) }
            require(method.peripheralMode == null || central)
        }
    }

    private fun request(central: Boolean, peripheral: Boolean, uuid: ByteArray): ByteArray {
        val reader = NdefRecord(
            NdefTypeNameFormat.EXTERNAL, text("iso.org:18013:readerengagement"), text("mdocreader"),
            // ReaderEngagement with version only, CBOR {0: "1.0"}.
            ByteString(byteArrayOf(0xa1.toByte(), 0, 0x63, 0x31, 0x2e, 0x30)),
        )
        val carriers = buildList {
            // Prefer a reader-hosted service. Retiring the holder's QR fallback can
            // invalidate other services in its GATT database during negotiated handover.
            if (peripheral) add(NfcMdocCarrierCodec.encode(
                DeviceRetrievalMethod.Ble(centralMode = BleCentralMode(uuid)),
                text("1"), listOf(reader), NfcMdocActor.READER,
            ))
            if (central) add(NfcMdocCarrierCodec.encode(
                DeviceRetrievalMethod.Ble(peripheralMode = BlePeripheralMode(uuid)),
                text("0"), listOf(reader), NfcMdocActor.READER, omitBleUuid = true,
            ))
        }
        return NfcHandoverCodec.encodeRequest(carriers)
    }

    private fun parseSelect(select: ByteArray, request: ByteArray?, readerUuid: ByteArray?): ReaderEngagement {
        val message = NfcHandoverCodec.validateSelect(select)
        val device = message.outerMessage.records.single {
            it.typeNameFormat == NdefTypeNameFormat.EXTERNAL &&
                it.type == text("iso.org:18013:deviceengagement") && it.identifier == text("mdoc")
        }
        if (request != null) require(message.carriers.size == 1) { "Expected one negotiated carrier" }
        val methods = message.carriers.filter {
            it.carrierRecord.type == text("application/vnd.bluetooth.le.oob")
        }.map { carrier ->
            require(device in carrier.auxiliaryRecords)
            val method = NfcMdocCarrierCodec.decode(carrier, NfcMdocActor.HOLDER, readerUuid)
            require(method is DeviceRetrievalMethod.Ble)
            if (method.peripheralMode != null) {
                // Only a reader-owned endpoint can inherit an omitted UUID from Hr.
                NfcMdocCarrierCodec.decode(carrier, NfcMdocActor.HOLDER)
            }
            method
        }
        return ReaderEngagement(
            device.payload,
            MdocSessionHandover.NfcConnection(ByteString(select), request?.let { ByteString(it) }),
            methods,
        )
    }

    private suspend fun transact(message: ByteArray, service: NfcTnepCodec.ServiceParameters): ByteArray {
        require(message.size <= service.maximumNdefSize.toInt() && message.size + 2 <= fileSize)
        if (message.size + 2 <= writeLimit) {
            update(0, length(message.size) + message)
        } else {
            update(0, length(0))
            for (offset in message.indices step writeLimit) {
                update(offset + 2, message.copyOfRange(offset, minOf(message.size, offset + writeLimit)))
            }
            update(0, length(message.size))
        }
        val wait = ceil(2.0.pow(service.waitingTimeExponent.toInt() / 4.0 - 1)).toLong()
        repeat(service.maximumWaitExtensions.toInt() + 1) {
            delay(wait)
            val response = readMessage()
            if (response.isNotEmpty()) return response
        }
        throw ProximityException(ProximityError.Transport("nfc_timeout", "The NFC handover timed out"))
    }

    private suspend fun readMessage(): ByteArray {
        val size = readBinary(0, 2).short(0)
        require(size + 2 <= fileSize)
        val bytes = ByteArray(size)
        for (offset in bytes.indices step readLimit) {
            readBinary(offset + 2, minOf(readLimit, size - offset)).copyInto(bytes, offset)
        }
        return bytes
    }

    private suspend fun select(file: Int) {
        send(NfcCommandApdu(0u, 0xa4u, 0u, 0x0cu, ByteString(length(file))))
    }

    private suspend fun readBinary(offset: Int, count: Int): ByteArray = send(
        NfcCommandApdu(0u, 0xb0u, (offset ushr 8).toUByte(), offset.toUByte(), expectedResponseDataLength = count),
    ).also { require(it.size == count) }

    private suspend fun update(offset: Int, data: ByteArray) {
        send(NfcCommandApdu(0u, 0xd6u, (offset ushr 8).toUByte(), offset.toUByte(), ByteString(data)))
    }

    private suspend fun send(command: NfcCommandApdu): ByteArray {
        val bytes = command.encode()
        val reply = try {
            exchange(bytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ProximityException) {
            throw failure
        } catch (failure: Exception) {
            throw ProximityException(ProximityError.Transport("nfc_interrupted", "NFC exchange interrupted"), failure)
        }
        val response = NfcResponseApdu.decode(reply)
        if (!selected && (response.statusWord == NfcStatusWord.CONDITIONS_NOT_SATISFIED ||
                response.statusWord == NfcStatusWord.FILE_NOT_FOUND)
        ) throw ProximityException(ProximityError.Transport("nfc_wallet_not_ready", "Select the wallet and tap again"))
        if (response.statusWord != NfcStatusWord.SUCCESS) throw ProximityException(
            ProximityError.Transport("nfc_command_failed", "The wallet rejected an NFC handover command"),
        )
        return response.data.toByteArray()
    }

    private fun text(value: String) = ByteString(value.encodeToByteArray())
    private fun length(value: Int) = byteArrayOf((value ushr 8).toByte(), value.toByte())
    private fun ByteArray.short(offset: Int) = ((this[offset].toInt() and 255) shl 8) or (this[offset + 1].toInt() and 255)
}
