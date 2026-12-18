@file:OptIn(ExperimentalForeignApi::class)

package id.walt.mdoc.proximity.mobile

import id.walt.mdoc.proximity.ProximityCloseReason
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import platform.CoreBluetooth.CBCentralManager
import platform.CoreBluetooth.CBCentralManagerDelegateProtocol
import platform.CoreBluetooth.CBCentralManagerStatePoweredOn
import platform.CoreBluetooth.CBCentralManagerStateUnknown
import platform.CoreBluetooth.CBCharacteristic
import platform.CoreBluetooth.CBCharacteristicWriteWithoutResponse
import platform.CoreBluetooth.CBL2CAPChannel
import platform.CoreBluetooth.CBPeripheral
import platform.CoreBluetooth.CBPeripheralDelegateProtocol
import platform.CoreBluetooth.CBService
import platform.CoreBluetooth.CBUUID
import platform.CoreFoundation.CFAbsoluteTime
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.darwin.NSObject
import kotlin.math.min

internal class IosBleCentralRole(
    override val serviceUuid: BleServiceUuid,
    private val expectedIdent: ByteArray?,
    private val preferL2cap: Boolean,
    private val sessionScope: CoroutineScope,
) : BlePreparedPlatformRole {
    override val role: BlePlatformRole = BlePlatformRole.CENTRAL_CLIENT
    override val l2capPsm: UInt? = null
    private val started = atomic(false)
    private val closed = atomic(false)
    private val session = IosCentralGattSession(serviceUuid, if (expectedIdent == null) BleGattService.MDOC else BleGattService.READER)
    private var connection: BleRawConnection? = null
    private val completion: DisposableHandle? = sessionScope.coroutineContext[Job]?.invokeOnCompletion {
        close(ProximityCloseReason.CANCELLED)
    }

    override suspend fun awaitConnection(): BleRawConnection = withContext(Dispatchers.Main) {
        check(started.compareAndSet(false, true)) { "A prepared BLE central-client role can be awaited only once" }
        try {
            val characteristics = session.connectAndDiscover()
            establishBleCentralBearer(
                characteristics, expectedIdent, preferL2cap,
                read = session::read,
                subscribe = session::subscribe,
                write = session::write,
                openL2cap = { psm ->
                    session.openL2cap(psm.toUShort())?.let { channel ->
                        IosL2capConnection(channel, sessionScope, session::close)
                    }
                },
                gatt = { IosCentralGattConnection(session, characteristics.state, characteristics.clientToServer) },
            ).also {
                connection = it
                if (closed.value) {
                    it.close(ProximityCloseReason.CANCELLED)
                    throw CancellationException("BLE role is closed")
                }
            }
        } catch (cancelled: CancellationException) {
            close(ProximityCloseReason.CANCELLED)
            throw cancelled
        } catch (failure: Throwable) {
            close(ProximityCloseReason.CANCELLED)
            throw failure
        }
    }

    override fun close(reason: ProximityCloseReason) {
        if (!closed.compareAndSet(false, true)) return
        completion?.dispose()
        connection?.close(reason) ?: session.close()
    }
}

private sealed interface IosCentralEvent {
    data class State(val value: Long) : IosCentralEvent
    data class Discovered(val peripheral: CBPeripheral) : IosCentralEvent
    data class Connected(val peripheral: CBPeripheral) : IosCentralEvent
    data class ConnectFailed(val error: NSError?) : IosCentralEvent
    data class Disconnected(val error: NSError?) : IosCentralEvent
    data class Services(val error: NSError?) : IosCentralEvent
    data class Characteristics(val service: CBService, val error: NSError?) : IosCentralEvent
    data class Value(val characteristic: CBCharacteristic, val error: NSError?) : IosCentralEvent
    data class NotificationState(val characteristic: CBCharacteristic, val error: NSError?) : IosCentralEvent
    data object ReadyToWrite : IosCentralEvent
    data class L2cap(val channel: CBL2CAPChannel?, val error: NSError?) : IosCentralEvent
}

internal class IosCentralGattSession(
    private val serviceUuid: BleServiceUuid,
    private val profile: BleGattService = BleGattService.READER,
    centralFactory: (CBCentralManagerDelegateProtocol) -> CBCentralManager = {
        CBCentralManager(delegate = it, queue = null, options = null)
    },
) {
    val incoming = Channel<ByteArray>(Channel.BUFFERED)
    private val events = Channel<IosCentralEvent>(Channel.UNLIMITED, onUndeliveredElement = { event ->
        (event as? IosCentralEvent.L2cap)?.channel?.closeStreams()
    })
    private val closed = atomic(false)
    private var peripheral: CBPeripheral? = null
    private var selectedService: CBService? = null
    private var serviceFailure: ProximityException? = null
    private val central: CBCentralManager
    var maximumPacketBytes: Int = 20
        private set

    private val peripheralDelegate = object : NSObject(), CBPeripheralDelegateProtocol {
        override fun peripheral(peripheral: CBPeripheral, didDiscoverServices: NSError?) {
            if (closed.value || peripheral != this@IosCentralGattSession.peripheral) return
            events.trySend(IosCentralEvent.Services(didDiscoverServices))
        }

        override fun peripheral(
            peripheral: CBPeripheral,
            didDiscoverCharacteristicsForService: CBService,
            error: NSError?,
        ) {
            if (closed.value || peripheral != this@IosCentralGattSession.peripheral) return
            events.trySend(IosCentralEvent.Characteristics(didDiscoverCharacteristicsForService, error))
        }

        @ObjCSignatureOverride
        override fun peripheral(
            peripheral: CBPeripheral,
            didUpdateNotificationStateForCharacteristic: CBCharacteristic,
            error: NSError?,
        ) {
            if (closed.value || peripheral != this@IosCentralGattSession.peripheral) return
            events.trySend(IosCentralEvent.NotificationState(didUpdateNotificationStateForCharacteristic, error))
        }

        @ObjCSignatureOverride
        override fun peripheral(
            peripheral: CBPeripheral,
            didUpdateValueForCharacteristic: CBCharacteristic,
            error: NSError?,
        ) {
            if (closed.value || peripheral != this@IosCentralGattSession.peripheral) return
            val uuid = didUpdateValueForCharacteristic.UUID.UUIDString.lowercase()
            when (uuid) {
                profile.serverToClient -> {
                    if (error != null) incoming.close(error.asFailure("BLE notification failed"))
                    else incoming.offerBlePacket(didUpdateValueForCharacteristic.value?.toByteArray() ?: ByteArray(0), ::close)
                }
                profile.state -> {
                    when {
                        error != null -> incoming.close(error.asFailure("BLE state notification failed"))
                        didUpdateValueForCharacteristic.value?.toByteArray()
                            ?.contentEquals(byteArrayOf(BLE_STATE_END)) == true -> incoming.close()
                        else -> incoming.close(
                            ProximityException(
                                ProximityError.Protocol("invalid_ble_state", "The reader sent an invalid BLE state value")
                            )
                        )
                    }
                }
                else -> events.trySend(IosCentralEvent.Value(didUpdateValueForCharacteristic, error))
            }
        }

        override fun peripheralIsReadyToSendWriteWithoutResponse(peripheral: CBPeripheral) {
            if (closed.value || peripheral != this@IosCentralGattSession.peripheral) return
            events.trySend(IosCentralEvent.ReadyToWrite)
        }

        override fun peripheral(peripheral: CBPeripheral, didOpenL2CAPChannel: CBL2CAPChannel?, error: NSError?) {
            if (closed.value || peripheral != this@IosCentralGattSession.peripheral) {
                didOpenL2CAPChannel?.closeStreams()
                return
            }
            if (events.trySend(IosCentralEvent.L2cap(didOpenL2CAPChannel, error)).isFailure) {
                didOpenL2CAPChannel?.closeStreams()
            }
        }

        override fun peripheral(peripheral: CBPeripheral, didModifyServices: List<*>) {
            if (closed.value || peripheral != this@IosCentralGattSession.peripheral) return
            // A wallet can retire its QR fallback service after NFC selects another
            // GATT service on the same peripheral. Only the selected instance owns our characteristics.
            val selected = selectedService ?: return
            if (didModifyServices.none { it == selected }) return
            val failure = iosTransportFailure("ble_service_changed", "The selected BLE service changed during the session")
            serviceFailure = failure
            events.close(failure)
            incoming.close(failure)
        }
    }

    @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
    private val centralDelegate = object : NSObject(), CBCentralManagerDelegateProtocol {
        override fun centralManagerDidUpdateState(cbCentralManager: CBCentralManager) {
            val state = cbCentralManager.state
            events.trySend(IosCentralEvent.State(state))
            if (state != CBCentralManagerStateUnknown && state != CBCentralManagerStatePoweredOn) {
                incoming.close(
                    iosTransportFailure("ble_unavailable", "CoreBluetooth became unavailable in state $state")
                )
            }
        }

        @ObjCSignatureOverride
        override fun centralManager(
            central: CBCentralManager,
            didDiscoverPeripheral: CBPeripheral,
            advertisementData: Map<Any?, *>,
            RSSI: NSNumber,
        ) {
            events.trySend(IosCentralEvent.Discovered(didDiscoverPeripheral))
        }

        @ObjCSignatureOverride
        override fun centralManager(central: CBCentralManager, didConnectPeripheral: CBPeripheral) {
            if (closed.value || central != this@IosCentralGattSession.central || didConnectPeripheral != peripheral) return
            events.trySend(IosCentralEvent.Connected(didConnectPeripheral))
        }

        @ObjCSignatureOverride
        override fun centralManager(central: CBCentralManager, didFailToConnectPeripheral: CBPeripheral, error: NSError?) {
            if (closed.value || central != this@IosCentralGattSession.central || didFailToConnectPeripheral != peripheral) return
            events.trySend(IosCentralEvent.ConnectFailed(error))
        }

        @ObjCSignatureOverride
        override fun centralManager(
            central: CBCentralManager,
            didDisconnectPeripheral: CBPeripheral,
            error: NSError?,
        ) {
            if (closed.value || central != this@IosCentralGattSession.central || didDisconnectPeripheral != peripheral) return
            handleDisconnect(error)
        }

        @ObjCSignatureOverride
        override fun centralManager(
            central: CBCentralManager,
            didDisconnectPeripheral: CBPeripheral,
            timestamp: CFAbsoluteTime,
            isReconnecting: Boolean,
            error: NSError?,
        ) {
            if (closed.value || central != this@IosCentralGattSession.central || didDisconnectPeripheral != peripheral) return
            handleDisconnect(error)
        }

        private fun handleDisconnect(error: NSError?) {
            events.trySend(IosCentralEvent.Disconnected(error))
            incoming.close(error?.asFailure("The BLE reader disconnected"))
        }
    }

    init {
        central = centralFactory(centralDelegate)
    }

    suspend fun connectAndDiscover(): BleReaderCharacteristics<CBCharacteristic> {
        awaitPoweredOn()
        central.scanForPeripheralsWithServices(
            listOf(CBUUID.UUIDWithString(serviceUuid.platformString())),
            options = null,
        )
        val discovered = awaitEvent<IosCentralEvent.Discovered>().peripheral
        central.stopScan()
        peripheral = discovered
        discovered.delegate = peripheralDelegate
        central.connectPeripheral(discovered, options = null)
        awaitEvent<IosCentralEvent.Connected>()
        discovered.discoverServices(listOf(CBUUID.UUIDWithString(serviceUuid.platformString())))
        awaitEvent<IosCentralEvent.Services>().error?.let { throw it.asFailure("BLE service discovery failed") }
        val service = discovered.services
            ?.filterIsInstance<CBService>()
            ?.singleOrNull { it.UUID.UUIDString.equals(serviceUuid.platformString(), ignoreCase = true) }
            ?: throw iosTransportFailure("ble_service_missing", "The reader does not expose the requested BLE service")
        selectedService = service
        discovered.discoverCharacteristics(characteristicUUIDs = null, forService = service)
        awaitEvent<IosCentralEvent.Characteristics> { it.service == service }.error?.let {
            throw it.asFailure("BLE characteristic discovery failed")
        }
        val available = service.characteristics?.filterIsInstance<CBCharacteristic>().orEmpty()
        fun required(uuid: String): CBCharacteristic = available.singleOrNull {
            it.UUID.UUIDString.equals(uuid, ignoreCase = true)
        } ?: throw iosTransportFailure("ble_characteristic_missing", "The reader BLE service is missing $uuid")
        maximumPacketBytes = min(
            BLE_MAX_GATT_PACKET_BYTES,
            discovered.maximumWriteValueLengthForType(CBCharacteristicWriteWithoutResponse).toInt(),
        ).coerceAtLeast(2)
        return BleReaderCharacteristics(
            state = required(profile.state),
            clientToServer = required(profile.clientToServer),
            serverToClient = required(profile.serverToClient),
            ident = if (profile == BleGattService.READER) required(BleGattUuid.READER_IDENT) else null,
            psm = available.singleOrNull { it.UUID.UUIDString.equals(BleGattUuid.READER_L2CAP_PSM, ignoreCase = true) },
        )
    }

    suspend fun read(characteristic: CBCharacteristic): ByteArray {
        serviceFailure?.let { throw it }
        val peer = peripheral ?: throw iosTransportFailure("ble_disconnected", "The BLE reader is unavailable")
        peer.readValueForCharacteristic(characteristic)
        val event = awaitEvent<IosCentralEvent.Value> { it.characteristic == characteristic }
        event.error?.let { throw it.asFailure("BLE characteristic read failed") }
        return characteristic.value?.toByteArray() ?: ByteArray(0)
    }

    suspend fun subscribe(characteristic: CBCharacteristic) {
        serviceFailure?.let { throw it }
        val peer = peripheral ?: throw iosTransportFailure("ble_disconnected", "The BLE reader is unavailable")
        peer.setNotifyValue(true, forCharacteristic = characteristic)
        val event = awaitEvent<IosCentralEvent.NotificationState> { it.characteristic == characteristic }
        event.error?.let { throw it.asFailure("BLE notification subscription failed") }
        if (!characteristic.isNotifying) throw iosTransportFailure(
            "ble_subscribe_failed",
            "CoreBluetooth did not enable the required BLE notification",
        )
    }

    suspend fun write(characteristic: CBCharacteristic, bytes: ByteArray) {
        serviceFailure?.let { throw it }
        val peer = peripheral ?: throw iosTransportFailure("ble_disconnected", "The BLE reader is unavailable")
        while (!peer.canSendWriteWithoutResponse) awaitEvent<IosCentralEvent.ReadyToWrite>()
        peer.writeValue(bytes.toNSData(), forCharacteristic = characteristic, type = CBCharacteristicWriteWithoutResponse)
        // Keep close from racing the final State=End write while CoreBluetooth applies backpressure.
        while (!peer.canSendWriteWithoutResponse) awaitEvent<IosCentralEvent.ReadyToWrite>()
    }

    suspend fun openL2cap(psm: UShort): CBL2CAPChannel? {
        serviceFailure?.let { throw it }
        val peer = peripheral ?: return null
        peer.openL2CAPChannel(psm)
        val event = awaitEvent<IosCentralEvent.L2cap>()
        return if (event.error == null) event.channel else null.also { event.channel?.closeStreams() }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runOnIosBleQueue {
            central.stopScan()
            peripheral?.let { central.cancelPeripheralConnection(it) }
            selectedService = null
            peripheral?.delegate = null
            central.delegate = null
        }
        events.cancel()
        incoming.close()
    }

    private suspend fun awaitPoweredOn() {
        var state = central.state
        while (state == CBCentralManagerStateUnknown) state = awaitEvent<IosCentralEvent.State>().value
        if (state != CBCentralManagerStatePoweredOn) throw iosTransportFailure(
            "ble_powered_off",
            "CoreBluetooth is unavailable in state $state",
        )
    }

    private suspend inline fun <reified T : IosCentralEvent> awaitEvent(
        crossinline predicate: (T) -> Boolean = { true },
    ): T {
        while (true) {
            val event = events.receive()
            serviceFailure?.let { failure ->
                (event as? IosCentralEvent.L2cap)?.channel?.closeStreams()
                throw failure
            }
            when (event) {
                is IosCentralEvent.ConnectFailed -> throw event.error?.asFailure("BLE connection failed")
                    ?: iosTransportFailure("ble_connect_failed", "CoreBluetooth could not connect to the reader")
                is IosCentralEvent.Disconnected -> throw event.error?.asFailure("The BLE reader disconnected")
                    ?: iosTransportFailure("ble_disconnected", "The BLE reader disconnected")
                is T -> if (predicate(event)) return event
                is IosCentralEvent.State -> if (event.value != CBCentralManagerStatePoweredOn) {
                    throw iosTransportFailure(
                        "ble_powered_off",
                        "CoreBluetooth became unavailable in state ${event.value}",
                    )
                }
                else -> (event as? IosCentralEvent.L2cap)?.channel?.closeStreams()
            }
        }
    }
}

private class IosCentralGattConnection(
    private val session: IosCentralGattSession,
    private val state: CBCharacteristic,
    private val clientToServer: CBCharacteristic,
) : BleRawConnection {
    override val bearer: BleRawBearer = BleRawBearer.GATT
    override val incoming = session.incoming
    override val maximumGattPacketBytes: Int get() = session.maximumPacketBytes

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.Main) {
        session.write(clientToServer, bytes)
    }
    override suspend fun finish() = withContext(Dispatchers.Main) {
        session.write(state, byteArrayOf(BLE_STATE_END))
        // BleMessageConnection keeps the link alive for queued writes without response.
    }
    override fun close(reason: ProximityCloseReason) = session.close()
}

private fun NSError.asFailure(message: String) = iosTransportFailure(
    "core_bluetooth_error",
    "$message: $localizedDescription",
)

private fun CBL2CAPChannel.closeStreams() = runOnIosBleQueue {
    inputStream?.close()
    outputStream?.close()
}
