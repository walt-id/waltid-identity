@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package id.walt.mdoc.proximity.mobile

import id.walt.mdoc.proximity.ProximityCloseReason
import id.walt.mdoc.proximity.mobile.testdoubles.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.io.bytestring.ByteString
import platform.CoreBluetooth.CBCharacteristic
import platform.CoreBluetooth.CBPeripheralManager
import platform.Foundation.NSData
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IosPeripheralGattCallbackTest {
    @Test fun acceptingAStreamKeepsItsChannelPublishedUntilTheSelectedConnectionCloses() = onSimulator {
        val fixture = Fixture(backgroundScope, ByteArray(16), preferL2cap = true)
        fixture.role.start()
        val manager = fixture.manager
        val first = WIDTestChannel(fixture.peer, byteArrayOf(1).toNSData())!!
        manager.delegate!!.peripheralManager(manager, didOpenL2CAPChannel = first, error = null)
        val selected = fixture.role.awaitConnection()
        assertEquals(0uL, WIDTestUnpublishCount(manager))
        val extra = WIDTestChannel(WIDTestReaderCentral()!!, byteArrayOf(2).toNSData())!!
        manager.delegate!!.peripheralManager(manager, didOpenL2CAPChannel = extra, error = null)
        runCurrent()
        assertEquals(0uL, WIDTestUnpublishCount(manager))
        assertEquals(0uL, WIDTestRemoveServicesCount(manager))
        assertContentEquals(byteArrayOf(1), selected.incoming.receive())
        selected.close(ProximityCloseReason.COMPLETED)
        fixture.role.close(ProximityCloseReason.COMPLETED)
        runCurrent()
        assertEquals(1uL, WIDTestUnpublishCount(manager))
        assertEquals(1uL, WIDTestRemoveServicesCount(manager))
    }

    @Test fun readerDrainsTheLastStreamBytesAfterTheWalletCloses() = onSimulator {
        val fixture = Fixture(backgroundScope, ByteArray(16), preferL2cap = true)
        fixture.role.start()
        val document = ByteString(ByteArray(48 * 1024) { it.toByte() })
        val frame = BleL2capMessageCodec.encode(document, document.size)
        val channel = WIDTestChannel(fixture.peer, frame.toNSData())!!
        fixture.manager.delegate!!.peripheralManager(fixture.manager, didOpenL2CAPChannel = channel, error = null)
        val raw = fixture.role.awaitConnection()
        assertEquals(BleRawBearer.L2CAP, raw.bearer)
        val reader = BleMessageConnection(raw, document.size, reader = true)
        // Wait for EOF to test draining queued chunks after a fast sender disconnects.
        assertEquals(ProximityCloseReason.PEER_DISCONNECTED, reader.awaitClosed())
        assertEquals(document, reader.receive())
        assertTrue(reader.readCount > 1)
        reader.close(ProximityCloseReason.COMPLETED)
        runCurrent()
        assertEquals(1uL, WIDTestRemoveServicesCount(fixture.manager))
    }

    @Test fun readerAdvertisesItsChannelUnderTheReaderUuidAndStillAcceptsGattStart() = onSimulator {
        val fixture = Fixture(backgroundScope, ByteArray(16), preferL2cap = true)
        val fallback = fixture.connect()
        val published = WIDTestPublishedService(fixture.manager)!!.characteristics!!
            .filterIsInstance<CBCharacteristic>().associateBy { it.UUID.UUIDString.lowercase() }
        assertTrue(BleGattUuid.MDOC_L2CAP_PSM !in published)
        assertContentEquals(byteArrayOf(0, 0, 0, 0x85.toByte()),
            published.getValue(BleGattUuid.READER_L2CAP_PSM).value!!.toByteArray())
        assertEquals(BleRawBearer.GATT, fallback.bearer)
        fallback.close(ProximityCloseReason.COMPLETED)
    }

    @Test fun backpressurePreservesExactPacketOrderAndCancellationDisposesOnce() = onSimulator {
        val fixture = Fixture(backgroundScope)
        val raw = fixture.connect()
        WIDTestSetUpdateReady(fixture.manager, false)
        val sending = async { raw.write(byteArrayOf(1, 2, 3)); raw.write(byteArrayOf(0, 4)) }
        runCurrent()
        assertTrue(WIDTestNotifications(fixture.manager)!!.isEmpty())
        fixture.manager.delegate!!.peripheralManagerIsReadyToUpdateSubscribers(fixture.manager)
        runCurrent()
        assertTrue(sending.isActive, "spurious readiness does not bypass native backpressure")
        WIDTestSetUpdateReady(fixture.manager, true)
        fixture.manager.delegate!!.peripheralManagerIsReadyToUpdateSubscribers(fixture.manager)
        runCurrent()
        sending.await()
        val sent = WIDTestNotifications(fixture.manager)!!
        assertEquals(2, sent.size)
        assertContentEquals(byteArrayOf(1, 2, 3), (sent[0] as NSData).toByteArray())
        assertContentEquals(byteArrayOf(0, 4), (sent[1] as NSData).toByteArray())
        raw.close(ProximityCloseReason.CANCELLED)
        raw.close(ProximityCloseReason.CANCELLED)
        runCurrent()
        assertEquals(1uL, WIDTestRemoveServicesCount(fixture.manager))
    }

    @Test fun unsubscribeUnblocksSendingWithoutWaitingForTheOuterDeadline() = onSimulator {
        val fixture = Fixture(backgroundScope)
        val raw = fixture.connect()
        WIDTestSetUpdateReady(fixture.manager, false)
        val sending = async { runCatching { raw.write(byteArrayOf(0, 1)) } }
        runCurrent()
        val delegate = fixture.manager.delegate!!
        delegate.peripheralManager(fixture.manager, central = WIDTestReaderCentral()!!,
            didUnsubscribeFromCharacteristic = fixture.role.outgoingData)
        runCurrent()
        assertTrue(sending.isActive, "a different central cannot cancel the selected one")
        delegate.peripheralManager(fixture.manager, central = fixture.peer,
            didUnsubscribeFromCharacteristic = fixture.role.outgoingData)
        runCurrent()
        assertTrue(sending.isCompleted, "selected peer loss must unblock the native notification")
        assertTrue(sending.await().isFailure)
        assertTrue(raw.incoming.receiveCatching().isClosed)
        raw.close(ProximityCloseReason.PEER_DISCONNECTED)
        runCurrent()
        assertEquals(1uL, WIDTestRemoveServicesCount(fixture.manager))
        assertTrue(WIDTestNotifications(fixture.manager)!!.isEmpty())
        val fresh = Fixture(backgroundScope)
        val recovered = fresh.connect()
        recovered.write(byteArrayOf(0, 9))
        assertContentEquals(byteArrayOf(0, 9), (WIDTestNotifications(fresh.manager)!!.single() as NSData).toByteArray())
        recovered.close(ProximityCloseReason.COMPLETED)
    }

    @Test fun selectedPeerWritesReachTheChannelAndOtherPeerCannotInjectOrTerminate() = onSimulator {
        val fixture = Fixture(backgroundScope)
        val raw = fixture.connect()
        val delegate = fixture.manager.delegate!!
        val other = WIDTestReaderCentral()!!
        for (characteristic in listOf(WIDTestInput(fixture.manager)!!, fixture.role.state)) {
            delegate.peripheralManager(fixture.manager, didReceiveWriteRequests = listOf(
                WIDTestWriteRequest(other, characteristic, byteArrayOf(BLE_STATE_END).toNSData())!!))
        }
        assertTrue(raw.incoming.tryReceive().isFailure)
        assertTrue(!raw.incoming.isClosedForReceive)
        delegate.peripheralManager(fixture.manager, didReceiveWriteRequests = listOf(
            WIDTestWriteRequest(fixture.peer, WIDTestInput(fixture.manager)!!, byteArrayOf(0, 7, 8).toNSData())!!))
        assertContentEquals(byteArrayOf(0, 7, 8), raw.incoming.receive())
        val end = WIDTestWriteRequest(fixture.peer, fixture.role.state, byteArrayOf(BLE_STATE_END).toNSData())!!
        delegate.peripheralManager(fixture.manager, didReceiveWriteRequests = listOf(end))
        delegate.peripheralManager(fixture.manager, didReceiveWriteRequests = listOf(end))
        runCurrent()
        assertTrue(raw.incoming.receiveCatching().isClosed)
        assertEquals(1uL, WIDTestRemoveServicesCount(fixture.manager))
    }

    @Test fun negotiatedReaderDrainsPortraitBurstBeforeEnd() = onSimulator {
        val fixture = Fixture(backgroundScope, ByteArray(16))
        val raw = fixture.connect()
        val manager = fixture.manager
        val delegate = manager.delegate!!
        val input = WIDTestInput(manager)!!
        val portrait = ByteArray(48 * 1024) { it.toByte() }
        val connection = BleMessageConnection(raw, portrait.size, reader = true)
        val packets = BleGattMessageCodec(portrait.size).encode(ByteString(portrait), 182)
        for (batch in packets.chunked(12)) {
            delegate.peripheralManager(manager, didReceiveWriteRequests = batch.map {
                WIDTestWriteRequest(fixture.peer, input, it.toNSData())!!
            })
        }
        delegate.peripheralManager(manager, didReceiveWriteRequests = listOf(
            WIDTestWriteRequest(fixture.peer, fixture.role.state, byteArrayOf(BLE_STATE_END).toNSData())!!,
        ))
        assertContentEquals(portrait, connection.receive()!!.toByteArray())
        assertTrue(raw.incoming.receiveCatching().isClosed)
    }

    @Test fun negotiatedReaderProcessesFinalFragmentsAndEndAsOneWriteTransaction() = onSimulator {
        val fixture = Fixture(backgroundScope, ByteArray(16))
        val raw = fixture.connect()
        val manager = fixture.manager
        val input = WIDTestInput(manager)!!
        val before = WIDTestResponseCount(manager)
        manager.delegate!!.peripheralManager(manager, didReceiveWriteRequests = listOf(
            WIDTestWriteRequest(fixture.peer, input, byteArrayOf(1, 4, 5).toNSData())!!,
            WIDTestWriteRequest(fixture.peer, input, byteArrayOf(0, 6).toNSData())!!,
            WIDTestWriteRequest(fixture.peer, fixture.role.state, byteArrayOf(BLE_STATE_END).toNSData())!!,
        ))
        assertEquals(before + 1uL, WIDTestResponseCount(manager))
        val codec = BleGattMessageCodec(1024)
        var message = codec.decode(raw.incoming.receive())
        while (message == null) message = codec.decode(raw.incoming.receive())
        assertContentEquals(byteArrayOf(4, 5, 6), message.toByteArray())
        assertTrue(raw.incoming.receiveCatching().isClosed)
    }

    @Test fun rejectedWriteBatchCannotInjectAnEarlierFragmentOrCloseTheSession() = onSimulator {
        val fixture = Fixture(backgroundScope, ByteArray(16))
        val raw = fixture.connect()
        val manager = fixture.manager
        val before = WIDTestResponseCount(manager)
        manager.delegate!!.peripheralManager(manager, didReceiveWriteRequests = listOf(
            WIDTestWriteRequest(fixture.peer, WIDTestInput(manager)!!, byteArrayOf(1, 4).toNSData())!!,
            WIDTestWriteRequest(WIDTestReaderCentral()!!, fixture.role.state, byteArrayOf(BLE_STATE_END).toNSData())!!,
        ))
        assertTrue(raw.incoming.tryReceive().isFailure)
        assertTrue(!raw.incoming.isClosedForReceive)
        assertEquals(before + 1uL, WIDTestResponseCount(manager))
        raw.close(ProximityCloseReason.CANCELLED)
    }

    @Test fun readerServicePublishesStaticIdentAndReaderDataCharacteristics() = onSimulator {
        val ident = ByteArray(16) { it.toByte() }
        val fixture = Fixture(backgroundScope, ident)
        val raw = fixture.connect()
        val published = WIDTestPublishedService(fixture.manager)!!.characteristics!!
            .filterIsInstance<CBCharacteristic>().associateBy { it.UUID.UUIDString.lowercase() }
        assertEquals(
            setOf(BleGattUuid.READER_STATE, BleGattUuid.READER_CLIENT_TO_SERVER,
                BleGattUuid.READER_SERVER_TO_CLIENT, BleGattUuid.READER_IDENT),
            published.keys,
        )
        assertContentEquals(ident, published.getValue(BleGattUuid.READER_IDENT).value!!.toByteArray())
        raw.close(ProximityCloseReason.COMPLETED)
    }

    private class Fixture(scope: CoroutineScope, ident: ByteArray? = null, preferL2cap: Boolean = false) {
        lateinit var manager: CBPeripheralManager
        val peer = WIDTestReaderCentral()!!
        val role = IosBlePeripheralRole(BleServiceUuid.parse("00112233-4455-6677-8899-aabbccddeeff"), preferL2cap, scope, ident) {
            WIDTestPeripheralManager(it)!!.also { manager = it }
        }
        suspend fun connect(): BleRawConnection {
            role.start()
            val delegate = manager.delegate!!
            for (characteristic in listOf(role.state, role.outgoingData)) {
                delegate.peripheralManager(manager, central = peer, didSubscribeToCharacteristic = characteristic)
            }
            delegate.peripheralManager(manager, didReceiveWriteRequests = listOf(
                WIDTestWriteRequest(peer, role.state, byteArrayOf(BLE_STATE_START).toNSData())!!))
            return role.awaitConnection()
        }
    }

    private fun onSimulator(block: suspend TestScope.() -> Unit) {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try { runTest(dispatcher, timeout = 10.seconds) { block() } }
        finally { Dispatchers.resetMain() }
    }
}
