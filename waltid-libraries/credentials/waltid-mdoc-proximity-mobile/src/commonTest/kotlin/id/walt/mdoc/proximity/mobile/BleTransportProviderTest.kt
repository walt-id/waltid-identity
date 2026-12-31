@file:OptIn(
    ExperimentalCoroutinesApi::class,
    ExperimentalSerializationApi::class,
)

package id.walt.mdoc.proximity.mobile

import kotlinx.io.bytestring.ByteString
import id.walt.mdoc.objects.engagement.BleCentralMode
import id.walt.mdoc.objects.engagement.BlePeripheralEndpoint
import id.walt.mdoc.objects.engagement.BlePeripheralMode
import id.walt.mdoc.objects.engagement.BlePeripheralServerOptions
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.proximity.EngagementContext
import id.walt.mdoc.proximity.MdocEngagementMode
import id.walt.mdoc.proximity.MdocProximityProfile
import id.walt.mdoc.proximity.ProximityCloseReason
import id.walt.mdoc.proximity.ReaderResponseConnection
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.proximity.ProximityTransportKind
import id.walt.mdoc.proximity.ReaderSelectedTransportOffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BleTransportProviderTest {
    private val centralUuid = BleServiceUuid.parse("00112233-4455-6677-8899-aabbccddeeff")
    private val peripheralUuid = BleServiceUuid.parse("ffeeddcc-bbaa-9988-8766-554433221100")
    private val context = EngagementContext(
        profile = MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
        maximumMessageBytes = 1024,
        engagementMode = MdocEngagementMode.Qr,
    )

    @Test
    fun `shared dual UUID is reserved for NFC while QR keeps independent services`() = runTest {
        val roles = BleMdocRoles.Dual(centralUuid, centralUuid)
        assertFailsWith<IllegalArgumentException> { provider(roles, FakePlatform()).prepare(context, this) }
        val prepared = provider(roles, FakePlatform()).prepare(context.copy(engagementMode = MdocEngagementMode.Nfc), this)
        val method = assertIs<DeviceRetrievalMethod.Ble>(prepared.connectionMethod)
        assertContentEquals(method.centralMode!!.uuid, method.peripheralMode!!.uuid)
        prepared.close(ProximityCloseReason.COMPLETED)
    }

    @Test
    fun `capability keeps runtime failure separate from implemented profile support`() = runTest {
        val platform = FakePlatform(
            BleProximityAvailability.Unavailable("permission_missing", "Bluetooth permission is missing")
        )
        val provider = provider(BleMdocRoles.CentralClient(centralUuid), platform)

        val capability = provider.capability(context)

        assertTrue(capability.implemented)
        assertTrue(capability.profilePermitted)
        assertFalse(capability.runtimeAvailable)
        assertFalse(capability.sessionSelected)
        assertEquals("permission_missing", capability.unavailableReason?.code)
    }

    @Test
    fun `role selection and availability reject ambiguous preflight states`() {
        assertEquals(BleMdocRoleSelection.CENTRAL_CLIENT, BleMdocRoles.CentralClient(centralUuid).selection)
        assertEquals(BleMdocRoleSelection.PERIPHERAL_SERVER, BleMdocRoles.PeripheralServer(peripheralUuid).selection)
        assertEquals(BleMdocRoleSelection.DUAL, BleMdocRoles.Dual(centralUuid, peripheralUuid).selection)
        assertFailsWith<IllegalArgumentException> { BleProximityAvailability.Unavailable("", "Unavailable") }
        assertFailsWith<IllegalArgumentException> { BleProximityAvailability.Unavailable("unavailable", "") }
    }

    @Test
    fun `dual preparation exposes only successfully prepared role without an illegal method`() = runTest {
        val platform = FakePlatform().apply { centralFailure = IllegalStateException("scanner failed") }
        val provider = provider(BleMdocRoles.Dual(centralUuid, peripheralUuid), platform)

        val prepared = provider.prepare(context, this)
        val method = assertIs<DeviceRetrievalMethod.Ble>(prepared.connectionMethod)

        assertNull(method.centralMode)
        assertContentEquals(peripheralUuid.encoded().toByteArray(), method.peripheralMode!!.uuid)
        assertEquals(0x80u, assertIs<BlePeripheralEndpoint.Mdoc>(method.peripheralEndpoint).options.psm)
    }

    @Test
    fun `reader-selected combined BLE offer prefers and preserves the reader peripheral endpoint`() = runTest {
        val readerUuid = BleServiceUuid.parse("12345678-1234-4abc-9234-1234567890ab")
        val offered = DeviceRetrievalMethod.Ble(
            peripheralMode = BlePeripheralMode(peripheralUuid.encoded().toByteArray()),
            centralMode = BleCentralMode(readerUuid.encoded().toByteArray()),
            peripheralEndpoint = BlePeripheralEndpoint.Reader(BlePeripheralServerOptions(psm = 0x81u)),
        )
        val platform = FakePlatform()
        val provider = provider(BleMdocRoles.Dual(centralUuid, peripheralUuid), platform)
        val offer = ReaderSelectedTransportOffer.Method(offered)

        assertTrue(provider.acceptsReaderOffer(offer))
        val prepared = provider.prepareReaderSelected(offer, context, this)
        val selected = assertIs<DeviceRetrievalMethod.Ble>(prepared.connectionMethod)

        assertNull(selected.peripheralMode)
        assertContentEquals(readerUuid.encoded().toByteArray(), selected.centralMode!!.uuid)
        assertEquals(
            BlePeripheralServerOptions(psm = 0x81u),
            assertIs<BlePeripheralEndpoint.Reader>(selected.peripheralEndpoint).options,
        )
        assertEquals(readerUuid, platform.central.serviceUuid)
        assertTrue(platform.peripheral.closeReasons.isEmpty())
    }

    @Test
    fun `reader-selected NFC accepts an arbitrary exact 128-bit service UUID`() = runTest {
        val readerUuid = BleServiceUuid.parse("e4eaff77-2b04-2453-451a-6c2abf52f590")
        val offered = DeviceRetrievalMethod.Ble(
            centralMode = BleCentralMode(readerUuid.encoded().toByteArray()),
            peripheralEndpoint = BlePeripheralEndpoint.Reader(BlePeripheralServerOptions(psm = 0xf3u)),
        )
        val platform = FakePlatform()
        val provider = provider(BleMdocRoles.Dual(centralUuid, peripheralUuid), platform)

        val prepared = provider.prepareReaderSelected(
            ReaderSelectedTransportOffer.Method(offered),
            context.copy(engagementMode = MdocEngagementMode.Nfc),
            this,
        )

        assertEquals(readerUuid, platform.central.serviceUuid)
        assertContentEquals(
            readerUuid.encoded().toByteArray(),
            assertIs<DeviceRetrievalMethod.Ble>(prepared.connectionMethod).centralMode!!.uuid,
        )
    }

    @Test
    fun `conventional reader offer can defer the holder peripheral endpoint until preparation`() = runTest {
        val platform = FakePlatform()
        val provider = provider(BleMdocRoles.Dual(centralUuid, peripheralUuid), platform)
        val offer = ReaderSelectedTransportOffer.BlePeripheralServer

        assertTrue(provider.acceptsReaderOffer(offer))
        val prepared = provider.prepareReaderSelected(offer, context, this)
        val selected = assertIs<DeviceRetrievalMethod.Ble>(prepared.connectionMethod)

        assertNull(selected.centralMode)
        assertContentEquals(peripheralUuid.encoded().toByteArray(), selected.peripheralMode!!.uuid)
        assertEquals(0x80u, assertIs<BlePeripheralEndpoint.Mdoc>(selected.peripheralEndpoint).options.psm)
        assertEquals(peripheralUuid, platform.peripheral.serviceUuid)
    }

    @Test
    fun `role preparation timeout is normalized before engagement is advertised`() = runTest {
        val platform = FakePlatform().apply { centralPreparationGate = CompletableDeferred() }
        val provider = provider(BleMdocRoles.CentralClient(centralUuid), platform)

        val failure = assertFailsWith<ProximityException> { provider.prepare(context, this) }

        assertEquals("ble_prepare_failed", failure.error.code)
        assertEquals("ble_prepare_timeout", assertIs<ProximityException>(failure.cause).error.code)
    }

    @Test
    fun `central preparation receives exact derived Ident and loser closes after role race`() = runTest {
        val platform = FakePlatform()
        val provider = provider(BleMdocRoles.Dual(centralUuid, peripheralUuid), platform)
        val prepared = provider.prepare(context, this)
        val peripheralRaw = FakeRawConnection(BleRawBearer.GATT, 23)
        platform.peripheral.connection.complete(peripheralRaw)

        val connection = prepared.awaitConnection()

        assertContentEquals(BleIdent.derive(ByteString(ByteArray(32) { it.toByte() })), platform.centralIdent)
        assertEquals(listOf(ProximityCloseReason.LOST_RACE), platform.central.closeReasons)
        assertTrue(platform.peripheral.closeReasons.isEmpty())
        connection.close(ProximityCloseReason.COMPLETED)
        assertEquals(1, peripheralRaw.finishCount)
    }

    @Test
    fun `closure observation neither consumes packets nor starts the receive inactivity timeout`() = runTest {
        for (bearer in BleRawBearer.entries) {
            val platform = FakePlatform()
            val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context, this)
            val raw = FakeRawConnection(bearer, if (bearer == BleRawBearer.GATT) 23 else null)
            platform.central.connection.complete(raw)
            val connection = prepared.awaitConnection()
            val closed = async { connection.awaitClosed() }
            val cancelledWait = async { connection.awaitClosed() }
            runCurrent()
            cancelledWait.cancel()

            val packet = byteArrayOf(0, 1, 2)
            raw.incomingPackets.send(packet)
            advanceTimeBy(45_000)
            runCurrent()
            assertTrue(closed.isActive)
            assertContentEquals(packet, raw.incomingPackets.tryReceive().getOrThrow())
            assertTrue(raw.closeReasons.isEmpty())

            raw.incomingPackets.close()
            runCurrent()
            assertTrue(closed.isCompleted)
            assertEquals(ProximityCloseReason.PEER_DISCONNECTED, closed.await())
            prepared.close(ProximityCloseReason.PEER_DISCONNECTED)
        }
    }

    @Test
    fun `prepared transport forwards completion to its selected connection exactly once`() = runTest {
        val platform = FakePlatform()
        val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context, this)
        val raw = FakeRawConnection(BleRawBearer.GATT, 23)
        platform.central.connection.complete(raw)
        prepared.awaitConnection()

        prepared.close(ProximityCloseReason.COMPLETED)
        prepared.close(ProximityCloseReason.COMPLETED)

        assertEquals(1, raw.finishCount)
        assertEquals(listOf(ProximityCloseReason.COMPLETED), raw.closeReasons)
        assertEquals(listOf(ProximityCloseReason.COMPLETED), platform.central.closeReasons)
    }

    @Test
    fun `prepared listener remains available until its session owner closes it`() = runTest {
        val platform = FakePlatform()
        val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context, this)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { prepared.awaitConnection() }

        testScheduler.advanceTimeBy(30_001)
        assertFalse(pending.isCompleted)

        val raw = FakeRawConnection(BleRawBearer.GATT, 23)
        platform.central.connection.complete(raw)
        val connection = pending.await()
        val secondAwait = assertFailsWith<ProximityException> { prepared.awaitConnection() }

        assertEquals(ProximityTransportKind.BLE, connection.kind)
        assertEquals("ble_listener_unavailable", secondAwait.error.code)
        prepared.close(ProximityCloseReason.CANCELLED)
        assertEquals(listOf(ProximityCloseReason.CANCELLED), platform.central.closeReasons)
    }

    @Test
    fun `dual role failure preserves the first proximity error when every role fails`() = runTest {
        val platform = FakePlatform()
        val prepared = provider(BleMdocRoles.Dual(centralUuid, peripheralUuid), platform).prepare(context, this)
        platform.central.connection.completeExceptionally(
            ProximityException(
                ProximityError.Security(
                    "ble_ident_mismatch",
                    "The reader BLEIdent does not match EDeviceKeyBytes",
                )
            )
        )
        platform.peripheral.connection.completeExceptionally(IllegalStateException("advertiser failed"))

        val failure = assertFailsWith<ProximityException> { prepared.awaitConnection() }

        assertEquals("ble_ident_mismatch", failure.error.code)
        assertEquals(listOf(ProximityCloseReason.CANCELLED), platform.central.closeReasons)
        assertEquals(listOf(ProximityCloseReason.CANCELLED), platform.peripheral.closeReasons)
    }

    @Test
    fun `GATT connection serializes complete messages and reports orderly disconnect`() = runTest {
        val platform = FakePlatform()
        val provider = provider(BleMdocRoles.CentralClient(centralUuid), platform)
        val prepared = provider.prepare(context, this)
        val raw = FakeRawConnection(BleRawBearer.GATT, 5)
        platform.central.connection.complete(raw)
        val connection = prepared.awaitConnection()

        connection.send(ByteString(byteArrayOf(1, 2, 3, 4, 5, 6, 7)))
        raw.incomingPackets.send(byteArrayOf(1, 9, 8, 7, 6))
        raw.incomingPackets.send(byteArrayOf(0, 5, 4))

        assertEquals(listOf(5, 4), raw.writes.map(ByteArray::size))
        assertContentEquals(byteArrayOf(9, 8, 7, 6, 5, 4), connection.receive()!!.toByteArray())
        raw.incomingPackets.close()
        assertNull(connection.receive())
        assertEquals(listOf(ProximityCloseReason.PEER_DISCONNECTED), raw.closeReasons)
    }

    @Test
    fun `callback overflow reaches framed receiver as capacity failure`() = runTest {
        val platform = FakePlatform()
        val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context, this)
        val raw = FakeRawConnection(BleRawBearer.GATT, 5, capacity = 1)
        platform.central.connection.complete(raw)
        val connection = prepared.awaitConnection()
        assertTrue(raw.incomingPackets.offerBlePacket(byteArrayOf(1, 1, 2, 3, 4)) {
            raw.close(ProximityCloseReason.CANCELLED)
        })
        assertFalse(raw.incomingPackets.offerBlePacket(byteArrayOf(0, 5)) {
            raw.close(ProximityCloseReason.CANCELLED)
        })
        val failure = assertFailsWith<ProximityException> { connection.receive() }
        assertEquals("ble_receive_overflow", failure.error.code)
        assertEquals(listOf(ProximityCloseReason.CANCELLED), raw.closeReasons)
    }

    @Test
    fun `L2CAP connection rejects concurrent receive and truncated close`() = runTest {
        val platform = FakePlatform()
        val provider = provider(BleMdocRoles.CentralClient(centralUuid), platform)
        val prepared = provider.prepare(context, this)
        val raw = FakeRawConnection(BleRawBearer.L2CAP, null)
        platform.central.connection.complete(raw)
        val connection = prepared.awaitConnection()
        supervisorScope {
            val firstReceive = async(start = CoroutineStart.UNDISPATCHED) { connection.receive() }

            assertFailsWith<ProximityException> { connection.receive() }
            raw.incomingPackets.send(byteArrayOf(0, 0, 0, 4, 1, 2))
            raw.incomingPackets.close()
            val failure = assertFailsWith<ProximityException> { firstReceive.await() }
            assertEquals("truncated_ble_message", failure.error.code)
            assertEquals(listOf(ProximityCloseReason.PROTOCOL_ERROR), raw.closeReasons)
        }
    }

    @Test
    fun `stalled write times out and closes the connection`() = runTest {
        val platform = FakePlatform()
        val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context, this)
        val raw = FakeRawConnection(BleRawBearer.GATT, 23).apply {
            writeGate = CompletableDeferred()
        }
        platform.central.connection.complete(raw)
        val connection = prepared.awaitConnection()

        val failure = assertFailsWith<ProximityException> {
            connection.send(ByteString(byteArrayOf(1)))
        }

        assertEquals("ble_inactivity_timeout", failure.error.code)
        assertEquals(listOf(ProximityCloseReason.TIMEOUT), raw.closeReasons)
    }

    @Test
    fun `platform write failure is normalized at the shared transport boundary`() = runTest {
        val platform = FakePlatform()
        val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context, this)
        val cause = IllegalStateException("platform write failed")
        val raw = FakeRawConnection(BleRawBearer.GATT, 23).apply { writeFailure = cause }
        platform.central.connection.complete(raw)
        val connection = prepared.awaitConnection()

        val failure = assertFailsWith<ProximityException> {
            connection.send(ByteString(byteArrayOf(1)))
        }

        assertEquals("ble_send_failed", failure.error.code)
        assertIs<IllegalStateException>(failure.cause)
        assertEquals(cause.message, failure.cause?.message)
        assertEquals(listOf(ProximityCloseReason.PEER_DISCONNECTED), raw.closeReasons)
    }

    @Test
    fun `stalled orderly finish reports timeout and closes with timeout reason`() = runTest {
        val platform = FakePlatform()
        val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context, this)
        val raw = FakeRawConnection(BleRawBearer.GATT, 23).apply {
            finishGate = CompletableDeferred()
        }
        platform.central.connection.complete(raw)
        val connection = prepared.awaitConnection()

        val failure = assertFailsWith<ProximityException> {
            connection.close(ProximityCloseReason.COMPLETED)
        }

        assertEquals("ble_inactivity_timeout", failure.error.code)
        assertEquals(listOf(ProximityCloseReason.TIMEOUT), raw.closeReasons)
    }

    @Test
    fun `reader only waits for a write after the response`() = runTest {
        for (sendTermination in listOf(false, true)) {
            val raw = FakeRawConnection(BleRawBearer.GATT, 20)
            val connection = BleMessageConnection(raw, 1024, reader = true)
            connection.send(ByteString(byteArrayOf(1)))
            raw.incomingPackets.send(byteArrayOf(0, 42))
            assertEquals(ByteString(byteArrayOf(42)), connection.receive())
            if (sendTermination) connection.send(ByteString(byteArrayOf(2)))
            val start = testScheduler.currentTime
            connection.close(ProximityCloseReason.COMPLETED)
            assertEquals(if (sendTermination) 1000L else 0L, testScheduler.currentTime - start)
        }
    }

    @Test
    fun `completed GATT keeps the service alive for queued notifications until disconnect or deadline`() = runTest {
        for (disconnect in listOf(true, false)) {
            val raw = FakeRawConnection(BleRawBearer.GATT, 20)
            val platform = FakePlatform()
            val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context, this)
            platform.central.connection.complete(raw)
            val connection = prepared.awaitConnection()
            connection.send(ByteString(ByteArray(100)))
            val start = testScheduler.currentTime
            val closing = async { connection.close(ProximityCloseReason.COMPLETED) }
            advanceTimeBy(250)
            assertEquals(1, raw.finishCount)
            assertTrue(raw.closeReasons.isEmpty())
            if (disconnect) raw.incomingPackets.close()
            closing.await()
            assertEquals(if (disconnect) 250L else 1000L, testScheduler.currentTime - start)
            assertEquals(listOf(ProximityCloseReason.COMPLETED), raw.closeReasons)
        }
    }

    @Test
    fun `completed L2CAP connection lets the queued response reach the peer before closing`() = runTest {
        val platform = FakePlatform()
        val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context.copy(maximumMessageBytes = 8_192), this)
        val delegate = FakeRawConnection(BleRawBearer.L2CAP, null)
        val delivered = mutableListOf<ByteArray>()
        val raw = object : BleRawConnection by delegate {
            override suspend fun write(bytes: ByteArray) {
                // A native stream write accepts bytes before the radio has delivered them.
                val queued = bytes.copyOf()
                launch {
                    delay(250)
                    if (delegate.closeReasons.isEmpty()) delivered += queued
                }
            }
        }
        platform.central.connection.complete(raw)
        val connection = prepared.awaitConnection()
        val response = ByteString(ByteArray(4_574) { it.toByte() })

        connection.send(response)
        connection.close(ProximityCloseReason.COMPLETED)
        connection.close(ProximityCloseReason.COMPLETED)
        advanceUntilIdle()

        assertEquals(1, delivered.size, "Closing the native socket must not discard the queued response")
        assertContentEquals(response.toByteArray(), BleL2capMessageDecoder(8_192).feed(delivered.single()).single().toByteArray())
        assertEquals(listOf(ProximityCloseReason.COMPLETED), delegate.closeReasons)
    }

    @Test
    fun `L2CAP cancellation and failure close immediately`() = runTest {
        for (reason in listOf(ProximityCloseReason.CANCELLED, ProximityCloseReason.PROTOCOL_ERROR)) {
            val platform = FakePlatform()
            val prepared = provider(BleMdocRoles.CentralClient(centralUuid), platform).prepare(context, this)
            val raw = FakeRawConnection(BleRawBearer.L2CAP, null)
            platform.central.connection.complete(raw)
            val connection = prepared.awaitConnection()
            connection.send(ByteString(byteArrayOf(1)))

            connection.close(reason)

            assertEquals(0, raw.finishCount)
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(listOf(reason), raw.closeReasons)
        }
    }

    @Test
    fun `partial L2CAP response reports received and declared frame sizes and never discloses content`() = runTest {
        val raw = FakeRawConnection(BleRawBearer.L2CAP, null)
        val role = FakePreparedRole(BlePlatformRole.CENTRAL_CLIENT).also { it.connection.complete(raw) }
        val connection = connectReader { role } as ReaderBleConnection
        val frame = BleL2capMessageCodec.encode(ByteString(ByteArray(7_744)), 8_192)
        assertNull(connection.incompleteFrameBytes)
        repeat(4) { read -> raw.incomingPackets.send(frame.copyOfRange(read * 1_251, (read + 1) * 1_251)) }
        raw.incomingPackets.close()
        val failure = assertFailsWith<ProximityException> { connection.receive() }
        assertEquals("truncated_ble_message", failure.error.code)
        assertEquals(5_004L, connection.receivedBytes)
        assertEquals(4, connection.readCount)
        assertEquals(7_748L, connection.incompleteFrameBytes)
        connection.close(ProximityCloseReason.PROTOCOL_ERROR)
    }

    @Test
    fun `reader reassembles a fragmented L2CAP response and closes without a spurious drain`() = runTest {
        val raw = FakeRawConnection(BleRawBearer.L2CAP, null)
        val role = FakePreparedRole(BlePlatformRole.PERIPHERAL_SERVER).also { it.connection.complete(raw) }
        val connection = connectReader { role } as ReaderBleConnection
        connection.send(ByteString(byteArrayOf(1)))
        val document = ByteString(ByteArray(8_169) { it.toByte() })
        val bytes = BleL2capMessageCodec.encode(document, 16_384)
        raw.incomingPackets.send(bytes.copyOfRange(0, 2))
        raw.incomingPackets.send(bytes.copyOfRange(2, 1024))
        raw.incomingPackets.send(bytes.copyOfRange(1024, bytes.size))
        var receipts = 0
        assertEquals(document, connection.receiveResponse { receipts++ })
        assertEquals(1, receipts)
        assertTrue(connection.usesL2cap)
        assertFalse(connection.readerIsCentral)
        assertEquals(3, connection.readCount)
        assertEquals(bytes.size.toLong(), connection.receivedBytes)
        connection.close(ProximityCloseReason.COMPLETED)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(listOf(ProximityCloseReason.COMPLETED), role.closeReasons)
    }

    @Test
    fun `reader allows consent then drains a final response after peer termination without writing a second End`() = runTest {
        val raw = FakeRawConnection(BleRawBearer.GATT, 20)
        val role = FakePreparedRole(BlePlatformRole.CENTRAL_CLIENT).also { it.connection.complete(raw) }
        val connection = connectReader { role }
        var receipts = 0
        val response = async { (connection as ReaderResponseConnection).receiveResponse { receipts++ } }
        advanceTimeBy(45_000)
        assertEquals(0, receipts)
        raw.incomingPackets.send(byteArrayOf(1, 41))
        runCurrent()
        assertEquals(1, receipts)
        raw.incomingPackets.send(byteArrayOf(0, 42))
        raw.incomingPackets.close()
        assertEquals(ByteString(byteArrayOf(41, 42)), response.await())
        assertEquals(1, receipts)
        connection.close(ProximityCloseReason.COMPLETED)
        assertEquals(0, raw.finishCount)
        assertEquals(listOf(ProximityCloseReason.COMPLETED), role.closeReasons)
    }

    @Test
    fun `reader reports the last lost fragment immediately on End or after inactivity without End`() = runTest {
        for (end in listOf(true, false)) {
            val raw = FakeRawConnection(BleRawBearer.GATT, 20)
            val role = FakePreparedRole(BlePlatformRole.PERIPHERAL_SERVER).also { it.connection.complete(raw) }
            val connection = connectReader { role }
            val started = testScheduler.currentTime
            raw.incomingPackets.send(byteArrayOf(1, 41))
            if (end) raw.incomingPackets.close()
            val failure = assertFailsWith<ProximityException> { connection.receive() }
            assertEquals(if (end) "truncated_ble_message" else "ble_inactivity_timeout", failure.error.code)
            assertEquals(2L, (connection as ReaderBleConnection).receivedBytes)
            assertEquals(1, connection.readCount)
            assertFalse(connection.usesL2cap)
            assertEquals(if (end) 0L else 30_000L, testScheduler.currentTime - started)
            connection.close(ProximityCloseReason.CANCELLED)
        }
    }

    @Test
    fun `reader consent wait preserves the outer session deadline`() = runTest {
        val raw = FakeRawConnection(BleRawBearer.GATT, 20)
        val role = FakePreparedRole(BlePlatformRole.CENTRAL_CLIENT).also { it.connection.complete(raw) }
        val connection = connectReader { role }
        assertNull(withTimeoutOrNull(500) { connection.receive() ?: error("Unexpected disconnect") })
        connection.close(ProximityCloseReason.TIMEOUT)
        assertEquals(listOf(ProximityCloseReason.TIMEOUT), raw.closeReasons)
    }

    @Test
    fun `session cancellation closes every prepared role idempotently`() = runTest {
        val platform = FakePlatform()
        val sessionJob = Job()
        val sessionScope = CoroutineScope(coroutineContext + sessionJob)
        val prepared = provider(BleMdocRoles.Dual(centralUuid, peripheralUuid), platform).prepare(context, sessionScope)

        sessionJob.cancel()
        prepared.close(ProximityCloseReason.CANCELLED)
        prepared.close(ProximityCloseReason.CANCELLED)

        assertTrue(platform.central.closeReasons.isNotEmpty())
        assertTrue(platform.peripheral.closeReasons.isNotEmpty())
    }

    private fun provider(roles: BleMdocRoles, platform: FakePlatform) = DefaultBleProximityTransportProvider(
        BleProximityTransportConfiguration(
            roles = roles,
            eDeviceKeyBytes = ByteString(ByteArray(32) { it.toByte() }),
        ),
        platform,
    )
}

internal class FakePlatform(
    var platformCapability: BleProximityAvailability = BleProximityAvailability.Available,
) : BlePlatformAdapter {
    val central = FakePreparedRole(BlePlatformRole.CENTRAL_CLIENT)
    val peripheral = FakePreparedRole(BlePlatformRole.PERIPHERAL_SERVER, 0x80u)
    var centralFailure: Throwable? = null
    var peripheralFailure: Throwable? = null
    var centralPreparationGate: CompletableDeferred<Unit>? = null
    var centralIdent: ByteArray? = null

    override suspend fun capability(): BleProximityAvailability = platformCapability

    override suspend fun prepareCentralClient(
        serviceUuid: BleServiceUuid,
        expectedIdent: ByteArray,
        preferL2cap: Boolean,
        sessionScope: CoroutineScope,
    ): BlePreparedPlatformRole {
        centralPreparationGate?.await()
        centralFailure?.let { throw it }
        central.service = serviceUuid
        centralIdent = expectedIdent.copyOf()
        return central
    }

    override suspend fun preparePeripheralServer(
        serviceUuid: BleServiceUuid,
        preferL2cap: Boolean,
        sessionScope: CoroutineScope,
    ): BlePreparedPlatformRole {
        peripheralFailure?.let { throw it }
        peripheral.service = serviceUuid
        return peripheral
    }
}

internal class FakePreparedRole(
    override val role: BlePlatformRole,
    override val l2capPsm: UInt? = null,
) : BlePreparedPlatformRole {
    lateinit var service: BleServiceUuid
    override val serviceUuid: BleServiceUuid get() = service
    val connection = CompletableDeferred<BleRawConnection>()
    val closeReasons = mutableListOf<ProximityCloseReason>()
    private var closed = false

    override suspend fun awaitConnection(): BleRawConnection = connection.await()

    override fun close(reason: ProximityCloseReason) {
        if (closed) return
        closed = true
        closeReasons += reason
        if (!connection.isCompleted) connection.cancel()
    }
}

internal class FakeRawConnection(
    override val bearer: BleRawBearer,
    override val maximumGattPacketBytes: Int?,
    capacity: Int = Channel.UNLIMITED,
) : BleRawConnection {
    val incomingPackets = Channel<ByteArray>(capacity)
    override val incoming = incomingPackets
    val writes = mutableListOf<ByteArray>()
    var finishCount = 0
    var writeGate: CompletableDeferred<Unit>? = null
    var writeFailure: Throwable? = null
    var finishGate: CompletableDeferred<Unit>? = null
    val closeReasons = mutableListOf<ProximityCloseReason>()
    private var closed = false

    override suspend fun write(bytes: ByteArray) {
        writeGate?.await()
        writeFailure?.let { throw it }
        writes += bytes.copyOf()
    }

    override suspend fun finish() {
        finishGate?.await()
        finishCount++
    }

    override fun close(reason: ProximityCloseReason) {
        if (closed) return
        closed = true
        closeReasons += reason
        incomingPackets.close()
    }
}
