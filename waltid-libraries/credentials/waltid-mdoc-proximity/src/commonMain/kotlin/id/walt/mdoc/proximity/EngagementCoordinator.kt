package id.walt.mdoc.proximity

import kotlinx.io.bytestring.ByteString
import id.walt.crypto2.keys.Key
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Inputs shared by every engagement source prepared for one holder session.
 *
 * @constructor Use one session's key, matching profile decisions and protocol limits.
 */
data class MdocEngagementPreparationContext(
    /** Ephemeral holder key for the engagement. Keep its private material inside the session. */
    val eDeviceKey: Key,
    /** Selected profile, key encoding and engagement parameters. */
    val engagementContext: EngagementContext,
    /** Feature and curve choices to advertise. */
    val capabilities: MdocSessionCapabilities,
    /** Size and count budgets to enforce while preparing the engagement. */
    val limits: MdocProximityLimits,
)

/**
 * Display-safe facts available before a reader has selected an engagement path.
 *
 * @constructor Supply disjoint available and unavailable bearer sets. A present QR payload must be nonblank.
 */
class MdocEngagementReadiness(
    /** Exact text to encode into a QR image, or null without QR engagement. */
    val qrPayload: String?,
    availableTransports: Set<ProximityTransportKind>,
    unavailableTransports: Map<ProximityTransportKind, ProximityError>,
) {
    private val available = availableTransports.toSet()
    private val unavailable = unavailableTransports.toMap()
    /** Bearers the holder can currently offer. The reader still has to select one. */
    val availableTransports: Set<ProximityTransportKind> get() = available.toSet()
    /** Failed bearer preparations, keyed by transport. */
    val unavailableTransports: Map<ProximityTransportKind, ProximityError> get() = unavailable.toMap()
    init {
        require(qrPayload == null || qrPayload.isNotBlank()) { "A QR payload must not be blank" }
        require(availableTransports.intersect(unavailableTransports.keys).isEmpty()) {
            "A transport cannot be both available and unavailable"
        }
    }
}

/**
 * Exact protocol material and live bearer selected by one completed engagement.
 *
 * @constructor Pair the nonempty original engagement with its matching handover, connection and ephemeral key.
 */
data class MdocEngagedConnection(
    /** How the reader obtained this engagement. */
    val engagementMode: MdocEngagementMode,
    /** Exact encoded DeviceEngagement to bind into the transcript. */
    val deviceEngagement: ByteString,
    /** Handover belonging to this route, including any required original NFC bytes. */
    val sessionHandover: MdocSessionHandover,
    /** Live bearer carrying session messages. */
    val connection: ProximityConnection,
    /** Private key corresponding to the exact selected DeviceEngagement. Owned by the session. */
    val eDeviceKey: Key,
) {
    init {
        require(deviceEngagement.size > 0) { "DeviceEngagement must not be empty" }
        require(
            engagementMode is MdocEngagementMode.Qr && sessionHandover == MdocSessionHandover.Qr ||
                engagementMode is MdocEngagementMode.Nfc && sessionHandover != MdocSessionHandover.Qr
        ) {
            "The session handover must match the selected engagement mode"
        }
    }
}

/** One session-scoped QR or NFC engagement source, including every retrieval resource it advertises. */
interface PreparedMdocEngagement {
    /** Nonempty subset of source modes that were successfully prepared. */
    val modes: Set<MdocEngagementMode>
    /** Prepared payload and bearer availability for this source. */
    val readiness: MdocEngagementReadiness

    /** Waits until this engagement path produces an exact handover and a connected bearer. */
    suspend fun awaitConnection(): MdocEngagedConnection

    /** Idempotently closes this source, its unselected bearers, and any selected bearer it owns. */
    suspend fun close(reason: ProximityCloseReason)
}

/** Prepares one independent engagement path. Platform adapters remain behind implementations. */
interface MdocEngagementSource {
    /** Engagement modes this source owns exclusively during preparation. */
    val modes: Set<MdocEngagementMode>

    /** Arm this source in the supplied session scope. Release partial resources on failure. */
    suspend fun prepare(
        context: MdocEngagementPreparationContext,
        sessionScope: CoroutineScope,
    ): PreparedMdocEngagement
}

/** Successfully armed sources for one session. Close the surviving source after use. */
class PreparedMdocEngagements internal constructor(
    sources: List<PreparedMdocEngagement>,
    /** Combined readiness suitable for presenting the available engagements. */
    val readiness: MdocEngagementReadiness,
) {
    private val ownedSources = sources.toList()
    private val sourceModes = ownedSources.map { it to it.modes.toSet() }
    /** Prepared sources with disjoint engagement modes. */
    val sources: List<PreparedMdocEngagement> get() = ownedSources.toList()
    internal fun owns(source: PreparedMdocEngagement, mode: MdocEngagementMode): Boolean =
        sourceModes.any { (candidate, modes) -> candidate === source && mode in modes }
    init {
        require(sources.isNotEmpty()) { "At least one engagement source must be prepared" }
        require(sourceModes.flatMap { it.second }.distinct().size == sourceModes.sumOf { it.second.size }) {
            "An engagement mode may be prepared by only one source"
        }
    }
}

/**
 * The selected route after competing engagement paths have been closed.
 *
 * @constructor Keep the winning source together with the connection it produced.
 */
data class WinningMdocEngagement(
    /** Owner to close when the session ends. */
    val source: PreparedMdocEngagement,
    /** Selected connection and transcript material. */
    val engaged: MdocEngagedConnection,
)

/**
 * Owns the QR-versus-NFC race and deterministic loser cleanup.
 *
 * @constructor Create a coordinator for competing independent QR and NFC sources.
 */
class MdocEngagementCoordinator {
    /** Arm sources with disjoint modes. Returns usable paths when some preparations fail. */
    suspend fun prepare(
        sources: List<MdocEngagementSource>,
        context: MdocEngagementPreparationContext,
        sessionScope: CoroutineScope,
    ): PreparedMdocEngagements = coroutineScope {
        val ownedSources = sources.map { it to it.modes.toSet() }
        require(ownedSources.isNotEmpty()) { "At least one engagement source is required" }
        require(ownedSources.all { it.second.isNotEmpty() }) { "An engagement source must own at least one mode" }
        require(ownedSources.flatMap { it.second }.distinct().size == ownedSources.sumOf { it.second.size }) {
            "An engagement mode may be registered by only one source"
        }
        val prepared = mutableListOf<PreparedMdocEngagement>()
        val preparationFailures = mutableListOf<ProximityException>()
        try {
            ownedSources.forEach { (source, modes) ->
                val candidate = try {
                    source.prepare(context, sessionScope)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: ProximityException) {
                    if (failure.error !is ProximityError.Capability) throw failure
                    preparationFailures += failure
                    // Another configured engagement path may still be usable.
                    return@forEach
                }
                prepared += candidate
                require(candidate.modes.isNotEmpty() && modes.containsAll(candidate.modes)) {
                    "A prepared engagement must retain a nonempty subset of its source modes"
                }
                require((MdocEngagementMode.Qr in candidate.modes) == (candidate.readiness.qrPayload != null)) {
                    "Only a prepared QR engagement may expose a QR payload"
                }
            }
            if (prepared.isEmpty()) throw preparationFailures.first().also { first ->
                preparationFailures.drop(1).forEach(first::addSuppressed)
            }
            val qrPayloads = prepared.mapNotNull { it.readiness.qrPayload }
            require(qrPayloads.size <= 1) { "Only one prepared engagement may expose a QR payload" }
            val availableTransports = prepared.flatMap { it.readiness.availableTransports }.toSet()
            PreparedMdocEngagements(
                sources = prepared.toList(),
                readiness = MdocEngagementReadiness(
                    qrPayload = qrPayloads.singleOrNull(),
                    availableTransports = availableTransports,
                    unavailableTransports = prepared
                        .flatMap { it.readiness.unavailableTransports.entries }
                        .associate { it.toPair() }
                        .filterKeys { it !in availableTransports },
                ),
            )
        } catch (failure: Throwable) {
            closeAll(prepared, ProximityCloseReason.CANCELLED)
            throw failure
        }
    }

    /** Wait for a successful connection, close competing sources and return the owner to close after use. */
    suspend fun awaitWinner(prepared: PreparedMdocEngagements): WinningMdocEngagement = supervisorScope {
        val results = Channel<Pair<PreparedMdocEngagement, Result<MdocEngagedConnection>>>(prepared.sources.size)
        val jobs = prepared.sources.map { source ->
            launch {
                var connection: ProximityConnection? = null
                try {
                    val result = try {
                        Result.success(source.awaitConnection())
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        Result.failure(cancelled)
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                    connection = result.getOrNull()?.connection
                    results.send(source to result)
                    connection = null
                } catch (failure: Throwable) {
                    withContext(NonCancellable) { connection?.close(ProximityCloseReason.LOST_RACE) }
                    throw failure
                }
            }
        }
        var failureCloseReason = ProximityCloseReason.CANCELLED
        try {
            val failures = mutableListOf<Throwable>()
            var winner: WinningMdocEngagement? = null
            while (winner == null && failures.size < prepared.sources.size) {
                val (source, result) = results.receive()
                val engaged = result.getOrNull()
                if (engaged == null) {
                    failures += requireNotNull(result.exceptionOrNull())
                } else {
                    require(prepared.owns(source, engaged.engagementMode)) {
                        "An engaged connection must use a mode owned by its source"
                    }
                    winner = WinningMdocEngagement(source, engaged)
                }
            }
            val selected = winner ?: run {
                failureCloseReason = ProximityCloseReason.PEER_DISCONNECTED
                val first = failures.filterIsInstance<ProximityException>().firstOrNull()
                    ?: ProximityException(
                        ProximityError.Transport("engagement_failed", "All engagement paths failed"),
                        failures.firstOrNull(),
                    )
                failures.filter { it !== first && it !== first.cause }.forEach(first::addSuppressed)
                throw first
            }
            closeAll(prepared.sources.filterNot { it === selected.source }, ProximityCloseReason.LOST_RACE)
            jobs.forEach { if (it.isActive) it.cancelAndJoin() }
            selected
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                closeAll(prepared.sources, failureCloseReason)
                jobs.forEach { if (it.isActive) it.cancelAndJoin() }
            }
            throw failure
        } finally {
            results.close()
        }
    }

    private suspend fun closeAll(
        sources: Collection<PreparedMdocEngagement>,
        reason: ProximityCloseReason,
    ) = withContext(NonCancellable) {
        sources.forEach { source -> val _ = runCatching { source.close(reason) } }
    }
}

/**
 * Existing QR engagement expressed through the same source boundary used by NFC.
 *
 * @constructor Supply session transport providers. Preparation advertises only successfully armed methods.
 */
class QrMdocEngagementSource(
    transportProviders: List<ProximityTransportProvider>,
    private val transportCoordinator: TransportCoordinator = TransportCoordinator(),
    private val engagementFactory: MdocDeviceEngagementFactory = MdocDeviceEngagementFactory(),
) : MdocEngagementSource {
    private val transportProviders = transportProviders.toList()
    /** Offers only QR engagement, independently of the selected bearer. */
    override val modes: Set<MdocEngagementMode> = setOf(MdocEngagementMode.Qr)

    /** Prepares transports and builds a QR payload bound to their exact advertised methods. */
    override suspend fun prepare(
        context: MdocEngagementPreparationContext,
        sessionScope: CoroutineScope,
    ): PreparedMdocEngagement {
        val engagementContext = context.engagementContext.copy(engagementMode = MdocEngagementMode.Qr)
        val transports = transportCoordinator.prepare(transportProviders, engagementContext, sessionScope)
        return try {
            val engagement = engagementFactory.create(
                context.eDeviceKey,
                transports.connectionMethods,
                engagementContext,
                context.capabilities,
            )
            val exact = ByteString(engagement.engagement.encodedCopy())
            context.limits.requireEngagementOrHandover(exact)
            PreparedQrMdocEngagement(
                transports = transports,
                eDeviceKey = context.eDeviceKey,
                engagement = exact,
                qrPayload = requireNotNull(engagement.qrPayload),
                transportCoordinator = transportCoordinator,
            )
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                transports.transports.forEach { val _ = runCatching { it.close(ProximityCloseReason.CANCELLED) } }
            }
            throw failure
        }
    }
}

private class PreparedQrMdocEngagement(
    private val eDeviceKey: Key,
    private val transports: PreparedTransports,
    private val engagement: ByteString,
    qrPayload: String,
    private val transportCoordinator: TransportCoordinator,
) : PreparedMdocEngagement {
    override val modes: Set<MdocEngagementMode> = setOf(MdocEngagementMode.Qr)
    override val readiness: MdocEngagementReadiness = MdocEngagementReadiness(
        qrPayload = qrPayload,
        availableTransports = transports.transports.map { it.kind }.toSet(),
        unavailableTransports = transports.unavailable,
    )
    private val closeMutex = Mutex()
    private var closed = false

    override suspend fun awaitConnection(): MdocEngagedConnection {
        val winner = transportCoordinator.awaitWinner(transports)
        return MdocEngagedConnection(
            engagementMode = MdocEngagementMode.Qr,
            deviceEngagement = engagement,
            sessionHandover = MdocSessionHandover.Qr,
            connection = winner.connection,
            eDeviceKey = eDeviceKey,
        )
    }

    override suspend fun close(reason: ProximityCloseReason) {
        val shouldClose = closeMutex.withLock {
            if (closed) false else true.also { closed = true }
        }
        if (!shouldClose) return
        withContext(NonCancellable) {
            transports.transports.forEach { val _ = runCatching { it.close(reason) } }
        }
    }
}
