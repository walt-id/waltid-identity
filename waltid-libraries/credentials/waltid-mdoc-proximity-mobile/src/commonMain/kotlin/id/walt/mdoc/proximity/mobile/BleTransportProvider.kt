@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity.mobile

import kotlinx.io.bytestring.ByteString
import id.walt.mdoc.objects.engagement.BleCentralMode
import id.walt.mdoc.objects.engagement.BlePeripheralEndpoint
import id.walt.mdoc.objects.engagement.BlePeripheralMode
import id.walt.mdoc.objects.engagement.BlePeripheralServerOptions
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.proximity.EngagementContext
import id.walt.mdoc.proximity.MdocEngagementMode
import id.walt.mdoc.proximity.PreparedTransport
import id.walt.mdoc.proximity.ProximityCapability
import id.walt.mdoc.proximity.ProximityCloseReason
import id.walt.mdoc.proximity.ProximityConnection
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.proximity.ProximityTransportKind
import id.walt.mdoc.proximity.ReaderSelectedTransportOffer
import id.walt.mdoc.proximity.ReaderSelectedTransportProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class DefaultBleProximityTransportProvider(
    private val configuration: BleProximityTransportConfiguration,
    private val platform: BlePlatformAdapter,
) : ReaderSelectedTransportProvider {
    override val kind: ProximityTransportKind = ProximityTransportKind.BLE

    override suspend fun capability(context: EngagementContext): ProximityCapability {
        val platformCapability = platform.capability()
        val unavailable = (platformCapability as? BleProximityAvailability.Unavailable)?.let {
            ProximityError.Capability(it.code, it.message)
        }
        val available = platformCapability is BleProximityAvailability.Available
        return ProximityCapability(
            implemented = true,
            profilePermitted = true,
            runtimeAvailable = available,
            sessionSelected = available,
            unavailableReason = unavailable,
        )
    }

    override suspend fun prepare(context: EngagementContext, sessionScope: CoroutineScope): PreparedTransport {
        val dual = configuration.roles as? BleMdocRoles.Dual
        require(context.engagementMode != MdocEngagementMode.Qr || dual == null || dual.readerServiceUuid != dual.mdocServiceUuid) {
            "QR dual BLE roles use distinct transaction service UUIDs"
        }
        val capability = capability(context)
        if (!capability.mayPrepare) throw ProximityException(
            capability.unavailableReason ?: ProximityError.Capability("ble_unavailable", "BLE is unavailable")
        )
        val expectedIdent = BleIdent.derive(configuration.eDeviceKeyBytes)
        val preferL2cap = configuration.bearerPolicy is BleBearerPolicy.PreferL2cap
        val roles = mutableListOf<BlePreparedPlatformRole>()
        val failures = mutableListOf<Throwable>()
        try {
            suspend fun prepareCentral(uuid: BleServiceUuid) {
                try {
                    roles += withTimeout(BLE_SETUP_TIMEOUT) {
                        platform.prepareCentralClient(uuid, expectedIdent, preferL2cap, sessionScope)
                    }
                } catch (_: TimeoutCancellationException) {
                    failures += ProximityException(
                        ProximityError.Transport("ble_prepare_timeout", "BLE central-client preparation timed out")
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
            suspend fun preparePeripheral(uuid: BleServiceUuid) {
                try {
                    roles += withTimeout(BLE_SETUP_TIMEOUT) {
                        platform.preparePeripheralServer(uuid, preferL2cap, sessionScope)
                    }
                } catch (_: TimeoutCancellationException) {
                    failures += ProximityException(
                        ProximityError.Transport("ble_prepare_timeout", "BLE peripheral-server preparation timed out")
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
            when (val configuredRoles = configuration.roles) {
                is BleMdocRoles.CentralClient -> prepareCentral(configuredRoles.readerServiceUuid)
                is BleMdocRoles.PeripheralServer -> preparePeripheral(configuredRoles.mdocServiceUuid)
                is BleMdocRoles.Dual -> {
                    prepareCentral(configuredRoles.readerServiceUuid)
                    preparePeripheral(configuredRoles.mdocServiceUuid)
                }
            }
            if (roles.isEmpty()) throw ProximityException(
                ProximityError.Transport("ble_prepare_failed", "No configured BLE role could be prepared"),
                failures.firstOrNull(),
            )
            return PreparedBleTransport(
                roles = roles.toList(),
                maximumMessageBytes = context.maximumMessageBytes,
                sessionJob = sessionScope.coroutineContext[Job],
            )
        } catch (failure: Throwable) {
            roles.forEach { it.close(ProximityCloseReason.CANCELLED) }
            throw failure
        } finally {
            expectedIdent.fill(0)
        }
    }

    override fun acceptsReaderOffer(offer: ReaderSelectedTransportOffer): Boolean {
        val allowed = configuration.roles.selection
        return when (offer) {
            ReaderSelectedTransportOffer.BlePeripheralServer ->
                allowed != BleMdocRoleSelection.CENTRAL_CLIENT
            is ReaderSelectedTransportOffer.Method -> {
                val offered = offer.value as? DeviceRetrievalMethod.Ble ?: return false
                if (offered.peripheralEndpoint is BlePeripheralEndpoint.Mdoc) return false
                (offered.centralMode != null && allowed != BleMdocRoleSelection.PERIPHERAL_SERVER) ||
                    (offered.peripheralMode != null && allowed != BleMdocRoleSelection.CENTRAL_CLIENT)
            }
        }
    }

    override suspend fun prepareReaderSelected(
        offer: ReaderSelectedTransportOffer,
        context: EngagementContext,
        sessionScope: CoroutineScope,
    ): PreparedTransport {
        require(acceptsReaderOffer(offer)) {
            "The BLE reader-selected offer is not permitted by the configured holder roles"
        }
        val allowed = configuration.roles.selection
        val exact = (offer as? ReaderSelectedTransportOffer.Method)?.value as? DeviceRetrievalMethod.Ble
        val readerEndpoint = exact?.centralMode?.takeIf {
            allowed != BleMdocRoleSelection.PERIPHERAL_SERVER
        }
        val selectedRoles = if (readerEndpoint != null) {
            BleMdocRoles.CentralClient(BleServiceUuid.fromBytes(readerEndpoint.uuid))
        } else {
            val holderUuid = exact?.peripheralMode?.uuid?.let(BleServiceUuid::fromBytes)
                ?: configuredPeripheralUuid()
                ?: error("The configured BLE provider has no holder peripheral endpoint")
            BleMdocRoles.PeripheralServer(holderUuid)
        }
        val prepared = DefaultBleProximityTransportProvider(
            configuration.copy(roles = selectedRoles),
            platform,
        ).prepare(context, sessionScope)
        return if (readerEndpoint == null) prepared else ReaderSelectedPreparedTransport(
            prepared,
            DeviceRetrievalMethod.Ble(
                centralMode = readerEndpoint,
                peripheralEndpoint = exact.peripheralEndpoint,
                extensions = exact.extensions,
            ),
        )
    }

    private fun configuredPeripheralUuid(): BleServiceUuid? = when (val roles = configuration.roles) {
        is BleMdocRoles.CentralClient -> null
        is BleMdocRoles.PeripheralServer -> roles.mdocServiceUuid
        is BleMdocRoles.Dual -> roles.mdocServiceUuid
    }

    private companion object {
        val BLE_SETUP_TIMEOUT = 30.seconds
    }
}

private class ReaderSelectedPreparedTransport(
    private val delegate: PreparedTransport,
    override val connectionMethod: DeviceRetrievalMethod,
) : PreparedTransport by delegate

private class PreparedBleTransport(
    private val roles: List<BlePreparedPlatformRole>,
    private val maximumMessageBytes: Int,
    sessionJob: Job?,
) : PreparedTransport {
    override val kind: ProximityTransportKind = ProximityTransportKind.BLE
    override val connectionMethod: DeviceRetrievalMethod = DeviceRetrievalMethod.Ble(
        peripheralMode = roles.singleOrNull { it.role == BlePlatformRole.PERIPHERAL_SERVER }?.let {
            BlePeripheralMode(it.serviceUuid.encoded().toByteArray())
        },
        centralMode = roles.singleOrNull { it.role == BlePlatformRole.CENTRAL_CLIENT }?.let {
            BleCentralMode(it.serviceUuid.encoded().toByteArray())
        },
        peripheralEndpoint = roles.singleOrNull { it.role == BlePlatformRole.PERIPHERAL_SERVER }
            ?.l2capPsm
            ?.let { BlePeripheralEndpoint.Mdoc(BlePeripheralServerOptions(psm = it)) },
    )

    private val closeMutex = Mutex()
    private var awaitStarted = false
    private var closed = false
    private var activeConnection: BleMessageConnection? = null
    private val sessionCompletion = sessionJob?.invokeOnCompletion {
        roles.forEach { role -> role.close(ProximityCloseReason.CANCELLED) }
    }

    override suspend fun awaitConnection(): ProximityConnection = supervisorScope {
        closeMutex.withLock {
            if (closed || awaitStarted) throw ProximityException(
                ProximityError.Transport("ble_listener_unavailable", "A prepared BLE listener can be awaited only once")
            )
            awaitStarted = true
        }
        val results = Channel<Pair<BlePreparedPlatformRole, Result<BleRawConnection>>>(roles.size)
        val jobs = roles.map { role ->
            launch {
                var delivered: BleRawConnection? = null
                try {
                    val result = try {
                        Result.success(role.awaitConnection())
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        Result.failure(cancelled)
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                    delivered = result.getOrNull()
                    results.send(role to result)
                    delivered = null
                } finally {
                    delivered?.close(ProximityCloseReason.LOST_RACE)
                }
            }
        }
        try {
            var failures = 0
            val causes = mutableListOf<Throwable>()
            var winner: Pair<BlePreparedPlatformRole, BleRawConnection>? = null
            while (winner == null && failures < roles.size) {
                val (role, result) = results.receive()
                result.onSuccess { winner = role to it }.onFailure {
                    failures++
                    causes += it
                }
            }
            jobs.forEach { if (it.isActive) it.cancelAndJoin() }
            val selected = winner ?: run {
                val roleFailure = causes.firstOrNull()
                if (roleFailure is ProximityException) throw roleFailure
                throw ProximityException(
                    ProximityError.Transport("ble_connection_failed", "Every prepared BLE role failed"),
                    roleFailure,
                )
            }
            roles.filterNot { it === selected.first }.forEach { it.close(ProximityCloseReason.LOST_RACE) }
            val connection = BleMessageConnection(selected.second, maximumMessageBytes)
            val accepted = closeMutex.withLock {
                if (closed) false else {
                    activeConnection = connection
                    true
                }
            }
            if (!accepted) {
                connection.close(ProximityCloseReason.CANCELLED)
                throw ProximityException(
                    ProximityError.Transport("ble_listener_unavailable", "The prepared BLE transport is closed")
                )
            }
            connection
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                jobs.forEach { if (it.isActive) it.cancelAndJoin() }
                roles.forEach { it.close(ProximityCloseReason.CANCELLED) }
            }
            throw failure
        } finally {
            results.close()
        }
    }

    override suspend fun close(reason: ProximityCloseReason) {
        withContext(NonCancellable) {
            var shouldClose = false
            val connection = closeMutex.withLock {
                if (closed) null else {
                    closed = true
                    shouldClose = true
                    sessionCompletion?.dispose()
                    activeConnection.also { activeConnection = null }
                }
            }
            if (!shouldClose) return@withContext
            try {
                connection?.close(reason)
            } finally {
                roles.forEach { it.close(reason) }
            }
        }
    }
}

internal class BleMessageConnection(
    private val raw: BleRawConnection,
    maximumMessageBytes: Int,
    private val reader: Boolean = false,
) : ProximityConnection {
    override val kind: ProximityTransportKind = ProximityTransportKind.BLE
    private val sendMutex = Mutex()
    private val receiveMutex = Mutex()
    private val closeMutex = Mutex()
    private val gattCodec = BleGattMessageCodec(maximumMessageBytes)
    private val l2capDecoder = BleL2capMessageDecoder(maximumMessageBytes)
    private val decodedL2cap = ArrayDeque<ByteString>()
    private val maximumMessageBytes = maximumMessageBytes
    private var closed = false
    private var readerWritePending = false
    internal var receivedBytes = 0L
        private set
    internal var readCount = 0
        private set
    internal val incompleteFrameBytes: Long? get() = l2capDecoder.incompleteFrameBytes
    private val closure = CompletableDeferred<ProximityCloseReason>()

    init {
        raw.incoming.invokeOnClose { closure.complete(ProximityCloseReason.PEER_DISCONNECTED) }
    }

    override suspend fun awaitClosed(): ProximityCloseReason = closure.await()

    override suspend fun receive(): ByteString? = receiveResponse {}

    internal suspend fun receiveResponse(onFirstFragment: () -> Unit): ByteString? {
        if (!receiveMutex.tryLock()) throw ProximityException(
            ProximityError.Transport("concurrent_receive", "A BLE connection supports one receive consumer")
        )
        try {
            decodedL2cap.removeFirstOrNull()?.let { return it }
            // The reader session deadline covers holder consent before the first response packet.
            var timeout = if (reader) Duration.INFINITE else BLE_INACTIVITY_TIMEOUT
            while (true) {
                // Bursts of portrait data can already be in the queue. Only start an inactivity
                // timer when the next packet actually requires waiting.
                currentCoroutineContext().ensureActive()
                val queued = raw.incoming.tryReceive()
                val result = if (queued.isSuccess || queued.isClosed) queued else {
                    withTimeoutOrNull(timeout) { raw.incoming.receiveCatching() } ?: run {
                        terminate(ProximityCloseReason.TIMEOUT)
                        throw ProximityException(
                            ProximityError.Transport("ble_inactivity_timeout", "The BLE peer was inactive for 30 seconds")
                        )
                    }
                }
                if (result.isClosed) {
                    result.exceptionOrNull()?.let { failure ->
                        if (failure is CancellationException) {
                            terminate(ProximityCloseReason.CANCELLED)
                            throw failure
                        }
                        val reason = if (
                            failure is ProximityException && failure.error is ProximityError.Protocol
                        ) ProximityCloseReason.PROTOCOL_ERROR else ProximityCloseReason.PEER_DISCONNECTED
                        terminate(reason)
                        throw normalizedTransportFailure(
                            failure,
                            code = "ble_receive_failed",
                            message = "The BLE bearer failed while receiving data",
                        )
                    }
                    val truncated = when (raw.bearer) {
                        BleRawBearer.GATT -> gattCodec.hasIncompleteMessage()
                        BleRawBearer.L2CAP -> l2capDecoder.hasIncompleteFrame()
                    }
                    if (truncated) {
                        terminate(ProximityCloseReason.PROTOCOL_ERROR)
                        throw ProximityException(
                            ProximityError.Protocol("truncated_ble_message", "The BLE bearer ended mid-message")
                        )
                    }
                    terminate(ProximityCloseReason.PEER_DISCONNECTED)
                    return null
                }
                val bytes = result.getOrThrow()
                if (reader) {
                    receivedBytes += bytes.size
                    readCount++
                    if (timeout == Duration.INFINITE) onFirstFragment()
                }
                timeout = BLE_INACTIVITY_TIMEOUT
                try {
                    val message = when (raw.bearer) {
                        BleRawBearer.GATT -> gattCodec.decode(bytes)
                        BleRawBearer.L2CAP -> {
                            decodedL2cap.addAll(l2capDecoder.feed(bytes))
                            decodedL2cap.removeFirstOrNull()
                        }
                    } ?: continue
                    // The reader request reached the holder. Only a subsequent outbound
                    // termination needs time to drain before close.
                    if (reader) closeMutex.withLock { readerWritePending = false }
                    return message
                } catch (failure: ProximityException) {
                    if (failure.error is ProximityError.Protocol) terminate(ProximityCloseReason.PROTOCOL_ERROR)
                    throw failure
                }
            }
        } finally {
            receiveMutex.unlock()
        }
    }

    override suspend fun send(message: ByteString) = sendMutex.withLock {
        closeMutex.withLock {
            if (closed) throw ProximityException(ProximityError.Transport("ble_closed", "The BLE connection is closed"))
            if (reader) readerWritePending = true
        }
        try {
            when (raw.bearer) {
                BleRawBearer.GATT -> {
                    val maximumPacketBytes = raw.maximumGattPacketBytes ?: throw ProximityException(
                        ProximityError.Transport("missing_gatt_mtu", "The BLE GATT connection has no negotiated packet size")
                    )
                    gattCodec.encode(message, maximumPacketBytes).forEach { packet ->
                        withTimeout(BLE_INACTIVITY_TIMEOUT) { raw.write(packet) }
                    }
                }
                BleRawBearer.L2CAP -> withTimeout(BLE_INACTIVITY_TIMEOUT) {
                    raw.write(BleL2capMessageCodec.encode(message, maximumMessageBytes))
                }
            }
        } catch (_: TimeoutCancellationException) {
            terminate(ProximityCloseReason.TIMEOUT)
            throw ProximityException(
                ProximityError.Transport("ble_inactivity_timeout", "The BLE peer made no write progress for 30 seconds")
            )
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { terminate(ProximityCloseReason.CANCELLED) }
            throw cancelled
        } catch (failure: ProximityException) {
            val reason = if (failure.error is ProximityError.Protocol) {
                ProximityCloseReason.PROTOCOL_ERROR
            } else {
                ProximityCloseReason.PEER_DISCONNECTED
            }
            withContext(NonCancellable) { terminate(reason) }
            throw failure
        } catch (failure: Throwable) {
            withContext(NonCancellable) { terminate(ProximityCloseReason.PEER_DISCONNECTED) }
            throw normalizedTransportFailure(
                failure,
                code = "ble_send_failed",
                message = "The BLE bearer failed while sending data",
            )
        }
    }

    override suspend fun close(reason: ProximityCloseReason) = withContext(NonCancellable) {
        sendMutex.withLock {
            val shouldClose = closeMutex.withLock {
                if (closed) false else {
                    closed = true
                    true
                }
            }
            if (shouldClose) {
                var finalReason = reason
                try {
                    if (reader) {
                        // The reader engine handles ISO termination. The holder can disconnect as
                        // soon as it sends the final response. A second GATT End could turn a valid
                        // presentation into a write failure. Allow queued final writes to drain.
                        if (closeMutex.withLock { readerWritePending } &&
                            (reason == ProximityCloseReason.COMPLETED || reason == ProximityCloseReason.PROTOCOL_ERROR)
                        ) {
                            withTimeoutOrNull(BLE_COMPLETION_DRAIN_DELAY) { closure.await() }
                        }
                    } else if (reason == ProximityCloseReason.COMPLETED) {
                        try {
                            withTimeout(BLE_INACTIVITY_TIMEOUT) { raw.finish() }
                            // Native writes may still be queued on the radio. Removing the service
                            // immediately can truncate the response even after onNotificationSent.
                            when (raw.bearer) {
                                BleRawBearer.GATT -> withTimeoutOrNull(BLE_COMPLETION_DRAIN_DELAY) { closure.await() }
                                BleRawBearer.L2CAP -> delay(BLE_COMPLETION_DRAIN_DELAY)
                            }
                        } catch (_: TimeoutCancellationException) {
                            finalReason = ProximityCloseReason.TIMEOUT
                            throw ProximityException(
                                ProximityError.Transport(
                                    "ble_inactivity_timeout",
                                    "The BLE peer made no finish progress for 30 seconds",
                                )
                            )
                        } catch (cancelled: CancellationException) {
                            finalReason = ProximityCloseReason.CANCELLED
                            throw cancelled
                        } catch (failure: ProximityException) {
                            finalReason = if (failure.error is ProximityError.Protocol) {
                                ProximityCloseReason.PROTOCOL_ERROR
                            } else {
                                ProximityCloseReason.PEER_DISCONNECTED
                            }
                            throw failure
                        } catch (failure: Throwable) {
                            finalReason = ProximityCloseReason.PEER_DISCONNECTED
                            throw normalizedTransportFailure(
                                failure,
                                code = "ble_finish_failed",
                                message = "The BLE bearer failed while finishing the session",
                            )
                        }
                    }
                } finally {
                    closure.complete(finalReason)
                    raw.close(finalReason)
                }
            }
        }
    }

    private suspend fun terminate(reason: ProximityCloseReason) {
        val shouldClose = closeMutex.withLock {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (shouldClose) {
            closure.complete(reason)
            raw.close(reason)
        }
    }

    private companion object {
        val BLE_INACTIVITY_TIMEOUT = 30.seconds
        val BLE_COMPLETION_DRAIN_DELAY = 1.seconds
    }
}

private fun normalizedTransportFailure(failure: Throwable, code: String, message: String): ProximityException =
    if (failure is ProximityException) failure
    else ProximityException(ProximityError.Transport(code, message), failure)
