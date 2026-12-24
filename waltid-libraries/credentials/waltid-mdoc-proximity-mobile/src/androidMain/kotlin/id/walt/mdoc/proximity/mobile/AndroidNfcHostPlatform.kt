package id.walt.mdoc.proximity.mobile

import kotlinx.io.bytestring.ByteString
import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import id.walt.mdoc.proximity.ProximityCloseReason
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.xmlpull.v1.XmlPullParser
import kotlin.time.Duration.Companion.milliseconds

internal val ANDROID_MDOC_REQUIRED_AIDS: Set<String> = setOf(
    "D2760000850101",
    "A0000002480400",
    "A0000002480401",
)

internal data class AndroidNfcAidGroupMetadata(
    val category: String?,
    val hasDescription: Boolean,
    val aids: Set<String>,
)

internal data class AndroidNfcServiceMetadata(
    val requiresDeviceUnlock: Boolean,
    val aidGroups: List<AndroidNfcAidGroupMetadata>,
)

internal fun validateAndroidMdocNfcServiceMetadata(
    metadata: AndroidNfcServiceMetadata,
): NfcHostAvailability.Unavailable? {
    if (!metadata.requiresDeviceUnlock) {
        return NfcHostAvailability.Unavailable(
            "nfc_service_invalid",
            "The mdoc NFC host service must require device unlock",
        )
    }
    if (metadata.aidGroups.size != 1) {
        return NfcHostAvailability.Unavailable(
            "nfc_service_invalid",
            "The mdoc NFC host service must declare one dedicated application-identifier group",
        )
    }
    val group = metadata.aidGroups.single()
    if (group.category != CardEmulation.CATEGORY_OTHER || !group.hasDescription) {
        return NfcHostAvailability.Unavailable(
            "nfc_service_invalid",
            "The mdoc NFC application-identifier group must be user-described and use category other",
        )
    }
    val missing = ANDROID_MDOC_REQUIRED_AIDS - group.aids
    if (missing.isNotEmpty()) {
        return NfcHostAvailability.Unavailable(
            "nfc_aids_missing",
            "The mdoc NFC host service is missing required application identifiers",
        )
    }
    if (group.aids != ANDROID_MDOC_REQUIRED_AIDS) {
        return NfcHostAvailability.Unavailable(
            "nfc_service_invalid",
            "The mdoc NFC host service application-identifier group must contain only the supported mdoc applications",
        )
    }
    return null
}

internal sealed interface AndroidNfcHostSystemState {
    data class Ready(val allApplicationsRouted: Boolean) : AndroidNfcHostSystemState
    data class Unavailable(
        val availability: NfcHostAvailability.Unavailable,
    ) : AndroidNfcHostSystemState
}

internal fun interface AndroidNfcHostEnvironment {
    fun inspect(): AndroidNfcHostSystemState
}

internal interface AndroidNfcForegroundRoute {
    fun enable(): Boolean
    fun disable(): Boolean
}

/** Serializes Android's process-wide preferred-service route by NFC session generation. */
internal object AndroidNfcForegroundRouteRegistry {
    private data class Lease(
        val generation: Long,
        val route: AndroidNfcForegroundRoute,
        val completion: DisposableHandle?,
    )

    private val mutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var lease: Lease? = null

    // The service must never block the Android main thread on the route mutex.
    val hasForegroundRoute: Boolean get() = lease != null

    // A temporary preference can look like a permanent default. Inspect it under the
    // same lock as release so an immediate restart obtains its own preference.
    suspend fun inspect(environment: AndroidNfcHostEnvironment): AndroidNfcHostSystemState = mutex.withLock {
        val state = withContext(Dispatchers.IO) { environment.inspect() }
        if (lease != null && state is AndroidNfcHostSystemState.Ready) {
            state.copy(allApplicationsRouted = false)
        } else state
    }

    suspend fun acquire(generation: Long, route: AndroidNfcForegroundRoute, owner: Job? = null): Boolean = mutex.withLock {
        if (!route.enable()) return@withLock false
        lease?.completion?.dispose()
        val completion = owner?.invokeOnCompletion { cleanupScope.launch { release(generation) } }
        lease = Lease(generation, route, completion)
        true
    }

    suspend fun release(generation: Long) = mutex.withLock {
        val owned = lease?.takeIf { it.generation == generation } ?: return@withLock
        owned.completion?.dispose()
        try {
            owned.route.disable()
        } finally {
            lease = null
        }
        Unit
    }

    suspend fun resetForTest() = mutex.withLock {
        val owned = lease
        lease = null
        owned?.completion?.dispose()
        owned?.route?.disable()
        Unit
    }
}

/** Foreground HCE routing owned by the Activity displaying the proximity session. */
private class AndroidNfcForegroundRouting(
    private val activity: Activity,
    private val service: ComponentName,
) : AndroidNfcForegroundRoute {
    private val cardEmulation: CardEmulation?
        get() = NfcAdapter.getDefaultAdapter(activity)?.let(CardEmulation::getInstance)

    override fun enable(): Boolean = cardEmulation?.setPreferredService(activity, service) == true
    override fun disable(): Boolean = try {
        cardEmulation?.unsetPreferredService(activity) == true
    } catch (_: IllegalArgumentException) {
        // Android already removes the preference when the Activity leaves the foreground.
        false
    }
}

internal class AndroidSystemNfcHostEnvironment(
    context: Context,
    private val service: ComponentName,
) : AndroidNfcHostEnvironment {
    private val applicationContext = context.applicationContext

    override fun inspect(): AndroidNfcHostSystemState {
        val manager = applicationContext.packageManager
        if (!manager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)) {
            return unavailable("nfc_hce_unsupported", "This Android device does not support NFC host card emulation")
        }
        val adapter = NfcAdapter.getDefaultAdapter(applicationContext)
            ?: return unavailable("nfc_adapter_unavailable", "This Android device has no NFC adapter")
        if (!adapter.isEnabled) return unavailable("nfc_powered_off", "NFC is powered off")
        val info = try {
            manager.getServiceInfo(service, PackageManager.GET_META_DATA)
        } catch (_: PackageManager.NameNotFoundException) {
            return unavailable("nfc_service_missing", "The mdoc NFC host service is not declared")
        }
        if (!info.enabled || !info.exported || info.permission != Manifest.permission.BIND_NFC_SERVICE) {
            return unavailable("nfc_service_invalid", "The mdoc NFC host service declaration is invalid")
        }
        val metadata = runCatching { serviceMetadata(info) }.getOrNull()
            ?: return unavailable("nfc_service_invalid", "The mdoc NFC host service metadata is invalid")
        validateAndroidMdocNfcServiceMetadata(metadata)?.let {
            return AndroidNfcHostSystemState.Unavailable(it)
        }
        val cardEmulation = runCatching { CardEmulation.getInstance(adapter) }.getOrNull()
            ?: return unavailable(
                "nfc_system_unavailable",
                "Android NFC card emulation is temporarily unavailable",
            )
        return AndroidNfcHostSystemState.Ready(
            allApplicationsRouted = ANDROID_MDOC_REQUIRED_AIDS.all {
                cardEmulation.isDefaultServiceForAid(service, it)
            },
        )
    }

    private fun serviceMetadata(info: ServiceInfo): AndroidNfcServiceMetadata {
        val parser = info.loadXmlMetaData(applicationContext.packageManager, HostApduService.SERVICE_META_DATA)
            ?: error("The mdoc NFC host service metadata is missing")
        return parser.use {
            var requiresDeviceUnlock = false
            val groups = mutableListOf<AndroidNfcAidGroupMetadata>()
            var currentCategory: String? = null
            var currentHasDescription = false
            var currentAids: MutableSet<String>? = null
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when {
                    event == XmlPullParser.START_TAG && parser.name == "host-apdu-service" -> {
                        requiresDeviceUnlock = parser.getAttributeBooleanValue(
                            ANDROID_NAMESPACE,
                            "requireDeviceUnlock",
                            false,
                        )
                    }
                    event == XmlPullParser.START_TAG && parser.name == "aid-group" -> {
                        check(currentAids == null) { "Nested NFC application-identifier groups are invalid" }
                        currentCategory = parser.getAttributeValue(ANDROID_NAMESPACE, "category")
                        currentHasDescription = !parser.getAttributeValue(
                            ANDROID_NAMESPACE,
                            "description",
                        ).isNullOrBlank()
                        currentAids = linkedSetOf()
                    }
                    event == XmlPullParser.START_TAG && parser.name == "aid-filter" -> {
                        val group = requireNotNull(currentAids) {
                            "An NFC application identifier must belong to a group"
                        }
                        val value = requireNotNull(parser.getAttributeValue(ANDROID_NAMESPACE, "name")) {
                            "An NFC application identifier cannot be empty"
                        }
                        check(group.add(value.uppercase())) {
                            "Duplicate NFC application identifier"
                        }
                    }
                    event == XmlPullParser.END_TAG && parser.name == "aid-group" -> {
                        groups += AndroidNfcAidGroupMetadata(
                            category = currentCategory,
                            hasDescription = currentHasDescription,
                            aids = requireNotNull(currentAids).toSet(),
                        )
                        currentCategory = null
                        currentHasDescription = false
                        currentAids = null
                    }
                }
                event = parser.next()
            }
            check(currentAids == null) { "The NFC application-identifier group is incomplete" }
            AndroidNfcServiceMetadata(requiresDeviceUnlock, groups)
        }
    }

    private fun unavailable(code: String, message: String) = AndroidNfcHostSystemState.Unavailable(
        NfcHostAvailability.Unavailable(code, message),
    )

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    }
}

private sealed interface AndroidNfcHostReadiness {
    data class Ready(val foregroundRoute: AndroidNfcForegroundRoute?) : AndroidNfcHostReadiness
    data class Unavailable(
        val availability: NfcHostAvailability.Unavailable,
    ) : AndroidNfcHostReadiness
}

/** Android HCE eligibility and generation-bound session registry adapter. */
public class AndroidNfcHostPlatformAdapter internal constructor(
    private val environment: AndroidNfcHostEnvironment,
    private val foregroundRoutingProvider: () -> AndroidNfcForegroundRoute?,
) : NfcHostPlatformAdapter {
    /**
     * Creates the Android HCE adapter for one app-owned mdoc service.
     *
     * `foregroundActivityProvider` supplies the currently resumed Activity only when Android needs
     * a session-scoped preferred-service route. The adapter always binds that route to the configured service.
     */
    public constructor(
        context: Context,
        service: ComponentName,
        foregroundActivityProvider: () -> Activity? = { null },
    ) : this(
        environment = AndroidSystemNfcHostEnvironment(context, service),
        foregroundRoutingProvider = {
            foregroundActivityProvider()?.let { AndroidNfcForegroundRouting(it, service) }
        },
    )

    /** Checks HCE, routing and radio readiness without arming the service. */
    override suspend fun capability(): NfcHostAvailability = when (val readiness = readiness()) {
        is AndroidNfcHostReadiness.Ready -> NfcHostAvailability.Available
        is AndroidNfcHostReadiness.Unavailable -> readiness.availability
    }

    /** Reserves one service generation and any required foreground routing until the returned session closes. */
    override suspend fun prepare(
        router: NfcHostApduRouter,
        sessionScope: CoroutineScope,
    ): NfcHostPreparation {
        val readiness = when (val current = readiness()) {
            is AndroidNfcHostReadiness.Ready -> current
            is AndroidNfcHostReadiness.Unavailable -> return NfcHostPreparation.Unavailable(current.availability)
        }
        val parentJob = sessionScope.coroutineContext[Job]
            ?: return unavailablePreparation(
                "nfc_session_scope_invalid",
                "The NFC card presentation requires a session-owned coroutine scope",
            )
        if (!parentJob.isActive) {
            return unavailablePreparation(
                "nfc_session_scope_inactive",
                "The NFC card presentation session is no longer active",
            )
        }
        val foregroundRouting = readiness.foregroundRoute
        val generation = try {
            AndroidNfcSessionRegistry.arm(router, parentJob)
        } catch (failure: AndroidNfcSessionAlreadyActiveException) {
            return unavailablePreparation(
                "nfc_session_already_active",
                "An NFC card presentation is already active",
            )
        } catch (failure: AndroidNfcGenerationExhaustedException) {
            return unavailablePreparation(
                "nfc_system_unavailable",
                "The NFC card presentation service is temporarily unavailable",
            )
        }
        return try {
            if (foregroundRouting != null &&
                !AndroidNfcForegroundRouteRegistry.acquire(generation, foregroundRouting, parentJob)
            ) {
                AndroidNfcSessionRegistry.disarm(generation, ProximityCloseReason.PLATFORM_UNAVAILABLE)
                return unavailablePreparation(
                    "nfc_foreground_routing_failed",
                    "Android could not select the mdoc NFC service for foreground routing",
                )
            }
            if (!AndroidNfcSessionRegistry.isCurrent(generation)) {
                AndroidNfcForegroundRouteRegistry.release(generation)
                return unavailablePreparation(
                    "nfc_session_scope_inactive",
                    "The NFC card presentation session is no longer active",
                )
            }
            NfcHostPreparation.Ready(AndroidPreparedNfcHostSession(generation))
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                AndroidNfcSessionRegistry.disarm(generation, ProximityCloseReason.CANCELLED)
                AndroidNfcForegroundRouteRegistry.release(generation)
            }
            throw failure
        }
    }

    private suspend fun readiness(): AndroidNfcHostReadiness = when (val state = AndroidNfcForegroundRouteRegistry.inspect(environment)) {
        is AndroidNfcHostSystemState.Unavailable -> AndroidNfcHostReadiness.Unavailable(state.availability)
        is AndroidNfcHostSystemState.Ready -> if (state.allApplicationsRouted) {
            AndroidNfcHostReadiness.Ready(null)
        } else {
            foregroundRoutingProvider()?.let(AndroidNfcHostReadiness::Ready)
                ?: AndroidNfcHostReadiness.Unavailable(
                    NfcHostAvailability.Unavailable(
                        "nfc_foreground_routing_required",
                        "The mdoc NFC service requires foreground routing for this session",
                    ),
                )
        }
    }

    private fun unavailablePreparation(code: String, message: String) = NfcHostPreparation.Unavailable(
        NfcHostAvailability.Unavailable(code, message),
    )
}

private class AndroidPreparedNfcHostSession(
    private val generation: Long,
) : PreparedNfcHostSession {
    private val closed = AtomicBoolean(false)

    override suspend fun close(reason: ProximityCloseReason) {
        try {
            if (closed.compareAndSet(false, true)) AndroidNfcSessionRegistry.disarm(generation, reason)
        } finally {
            // Handover closes APDU processing. The presentation owner closes the host
            // again at the terminal outcome, or its Job releases the route on cancellation.
            if (reason != ProximityCloseReason.HANDOVER_COMPLETED) AndroidNfcForegroundRouteRegistry.release(generation)
        }
    }
}

/**
 * Base service used by app-owned dedicated mdoc HostApduService declarations.
 *
 * @constructor Subclass this service and register the concrete class and mdoc AIDs in the app manifest. Android constructs the service.
 */
public abstract class AndroidMdocHostApduService : HostApduService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val commands = Channel<WorkItem>(capacity = 1)
    private var idleSelectionReported = false

    /**
     * Called on the main thread once per field when an idle service receives an NDEF SELECT.
     * Hosts may open their normal sharing UI. NDEF selection alone does not identify a reader
     * or authorize disclosure. The command is rejected and a fresh selection is required.
     */
    protected open fun onIdleNdefSelected(): Unit = Unit

    private val fieldGeneration = AtomicLong(NO_FIELD_GENERATION)
    // Lets the worker discard an asynchronous reply when its field has already deactivated.
    private val fieldEpoch = AtomicLong(0)

    init {
        serviceScope.launch {
            for (item in commands) {
                when (item) {
                    is WorkItem.Command -> {
                        item.session.beginResponseDelivery()
                        sendAsyncResponse(item, processResponse { item.session.process(item.command) })
                    }
                    is WorkItem.HandoverReply -> {
                        item.awaitResponse()?.let { sendAsyncResponse(item.pending, it) }
                    }
                }
            }
        }
    }

    /**
     * Processes one framework command for the currently armed generation.
     *
     * A `null` return delegates the response to [sendResponseApdu]; immediate status responses are
     * returned directly for early engagement and for commands rejected before processing.
     */
    final override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray? {
        if (commandApdu == null) return STATUS_WRONG_LENGTH.copyOf()
        val session = AndroidNfcSessionRegistry.current()
        if (session == null) {
            if (!idleSelectionReported && fieldGeneration.get() == NO_FIELD_GENERATION &&
                !AndroidNfcForegroundRouteRegistry.hasForegroundRoute && isNdefSelection(commandApdu)
            ) {
                idleSelectionReported = true
                onIdleNdefSelected()
            }
            return STATUS_CONDITIONS_NOT_SATISFIED.copyOf()
        }
        val boundGeneration = fieldGeneration.get()
        if (boundGeneration == NO_FIELD_GENERATION) {
            if (!fieldGeneration.compareAndSet(NO_FIELD_GENERATION, session.generation) &&
                fieldGeneration.get() != session.generation
            ) {
                return STATUS_CONDITIONS_NOT_SATISFIED.copyOf()
            }
        } else if (boundGeneration != session.generation) {
            return STATUS_CONDITIONS_NOT_SATISFIED.copyOf()
        }
        val pending = WorkItem.Command(session, commandApdu.copyOf(), fieldEpoch.get())
        if (session.canReplyInline()) return processInlineEngagement(pending)
        if (commands.trySend(pending).isFailure) {
            return STATUS_UNKNOWN_ERROR.copyOf()
        }
        return null
    }

    private fun isNdefSelection(bytes: ByteArray): Boolean {
        val command = runCatching { NfcCommandApdu.decode(bytes) }.getOrNull() ?: return false
        return command.cla.toInt() == 0 && command.instruction.toInt() == 0xa4 &&
            command.parameter1.toInt() == 4 && command.parameter2.toInt() in listOf(0, 12) &&
            command.data == MdocNfcAid.NDEF_APPLICATION
    }

    private fun processInlineEngagement(pending: WorkItem.Command): ByteArray? {
        val session = pending.session
        session.beginResponseDelivery()
        val response = AtomicReference<ByteString>()
        // Returning the response directly lets Android deliver it in the current command callback.
        // Once the handover commits, yield puts its potentially slow work on the service dispatcher.
        val processing = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            response.set(processResponse { session.processInline(pending.command) })
        }
        response.get()?.let { ready ->
            if (!AndroidNfcSessionRegistry.isCurrent(session.generation)) {
                session.responseAbandoned()
                return STATUS_CONDITIONS_NOT_SATISFIED.copyOf()
            }
            session.responseSent(ready)
            return ready.toByteArray()
        }
        if (!session.resumableAfterFieldLoss()) {
            val queued = commands.trySend(WorkItem.HandoverReply(pending) {
                processing.join()
                response.get()
            })
            if (queued.isSuccess) return null
        }
        // A suspension before commitment cannot fall back to the framework's unscoped reply queue.
        processing.cancel()
        session.responseAbandoned()
        AndroidNfcSessionRegistry.requestDisarm(session.generation, ProximityCloseReason.PLATFORM_UNAVAILABLE)
        return STATUS_CONDITIONS_NOT_SATISFIED.copyOf()
    }

    private suspend fun processResponse(process: suspend () -> ByteString): ByteString = try {
        process()
    } catch (cancelled: CancellationException) {
        if (serviceScope.coroutineContext[Job]?.isActive != true) throw cancelled
        ByteString(STATUS_UNKNOWN_ERROR)
    } catch (_: Throwable) {
        ByteString(STATUS_UNKNOWN_ERROR)
    }

    private fun sendAsyncResponse(pending: WorkItem.Command, response: ByteString) {
        if (pending.fieldEpoch != fieldEpoch.get()) {
            pending.session.responseAbandoned()
        } else if (AndroidNfcSessionRegistry.isCurrent(pending.session.generation)) {
            try {
                sendResponse(response.toByteArray())
                pending.session.responseSent(response)
            } catch (_: Exception) {
                AndroidNfcSessionRegistry.requestDisarm(
                    pending.session.generation, ProximityCloseReason.PLATFORM_UNAVAILABLE,
                )
            }
        }
    }

    /** Test seam around the final framework response API; production subclasses do not override it. */
    internal open fun sendResponse(response: ByteArray) {
        sendResponseApdu(response)
    }

    /**
     * Handles Android reporting NFC link loss or application deselection.
     *
     * Before the reader has committed to a handover, the session stays armed and only its per-field
     * state is reset, in order with the commands, so a reader that drops the field after selecting
     * the application and reconnects can select again. Otherwise the generation is invalidated.
     */
    final override fun onDeactivated(reason: Int) {
        idleSelectionReported = false
        val generation = fieldGeneration.getAndSet(NO_FIELD_GENERATION)
        fieldEpoch.incrementAndGet()
        if (generation == NO_FIELD_GENERATION) return
        val session = AndroidNfcSessionRegistry.current()?.takeIf { it.generation == generation }
        if (reason == DEACTIVATION_LINK_LOSS && session?.tryResetInline() == true) {
            return
        }
        AndroidNfcSessionRegistry.requestDisarm(
            generation,
            ProximityCloseReason.PEER_DISCONNECTED,
        )
    }

    /** Releases the service worker and invalidates any generation still owned by this service. */
    override fun onDestroy() {
        val generation = fieldGeneration.getAndSet(NO_FIELD_GENERATION)
        if (generation != NO_FIELD_GENERATION) {
            AndroidNfcSessionRegistry.requestDisarm(
                generation,
                ProximityCloseReason.PLATFORM_UNAVAILABLE,
            )
        }
        serviceScope.cancel()
        commands.close()
        super.onDestroy()
    }

    private sealed interface WorkItem {
        class Command(
            val session: AndroidNfcSessionRegistry.Session,
            val command: ByteArray,
            val fieldEpoch: Long,
        ) : WorkItem

        class HandoverReply(
            val pending: Command,
            val awaitResponse: suspend () -> ByteString?,
        ) : WorkItem
    }

    private companion object {
        const val NO_FIELD_GENERATION = 0L
        val STATUS_WRONG_LENGTH = byteArrayOf(0x67, 0x00)
        val STATUS_CONDITIONS_NOT_SATISFIED = byteArrayOf(0x69, 0x85.toByte())
        val STATUS_UNKNOWN_ERROR = byteArrayOf(0x6f, 0x00)
    }
}

internal object AndroidNfcSessionRegistry {
    internal interface Router {
        suspend fun process(command: ByteArray): ByteString
        suspend fun deactivate(reason: ProximityCloseReason)
        fun responseSent(response: ByteString) {}
        val conventionalHandoverStarted: Boolean get() = false
        fun canReplyInline(): Boolean = false
        suspend fun processInline(command: ByteArray): ByteString = process(command)
        fun tryResetInline(): Boolean = false

        /** Whether a field loss now leaves the session resumable; see [NfcHostApduRouter.resumableAfterFieldLoss]. */
        fun resumableAfterFieldLoss(): Boolean = false

    }

    private class CommonRouter(private val delegate: NfcHostApduRouter) : Router {
        private val reply = AtomicReference<NfcHostResponse?>(null)
        override suspend fun process(command: ByteArray): ByteString =
            delegate.processForDelivery(command).also(reply::set).bytes
        override fun responseSent(response: ByteString) {
            val pending = reply.get() ?: return
            if (pending.bytes === response && reply.compareAndSet(pending, null)) pending.delivered()
        }
        override suspend fun deactivate(reason: ProximityCloseReason) = delegate.deactivate(reason)
        override val conventionalHandoverStarted: Boolean get() = delegate.conventionalHandoverStarted
        override fun canReplyInline(): Boolean = resumableAfterFieldLoss()
        override suspend fun processInline(command: ByteArray): ByteString =
            delegate.processForDelivery(command) { yield() }.also(reply::set).bytes
        override fun tryResetInline(): Boolean = delegate.tryResetAfterFieldLoss()
        override fun resumableAfterFieldLoss(): Boolean = delegate.resumableAfterFieldLoss
    }

    class Session(
        val generation: Long,
        private val router: Router,
        parentJob: Job?,
    ) {
        private val closing = AtomicBoolean()
        val released = CompletableDeferred<Unit>()
        val isClosing: Boolean get() = closing.get()
        fun beginClose(): Boolean = closing.compareAndSet(false, true)

        private val responseDelivery = AtomicReference(CompletableDeferred(Unit))
        private val parentCompleted = AtomicBoolean(parentJob?.isActive == false)
        private val completion = parentJob?.invokeOnCompletion {
            parentCompleted.set(true)
            requestDisarm(generation, ProximityCloseReason.CANCELLED)
        }

        val isParentCompleted: Boolean get() = parentCompleted.get()

        fun beginResponseDelivery() {
            responseDelivery.updateAndGet { if (it.isCompleted) CompletableDeferred() else it }
        }

        fun responseSent(response: ByteString) {
            router.responseSent(response)
            val bytes = response.toByteArray()
            // 61xx requires another GET RESPONSE; staging or sending the first fragment is not completion.
            if (bytes.size >= 2 && bytes[bytes.size - 2] != 0x61.toByte()) {
                responseDelivery.get().complete(Unit)
            }
        }

        /** A response that will not be sent, because its field is gone, no longer holds up a closing session. */
        fun responseAbandoned() {
            responseDelivery.get().complete(Unit)
        }

        fun resumableAfterFieldLoss(): Boolean = router.resumableAfterFieldLoss()
        fun canReplyInline(): Boolean = router.canReplyInline()

        suspend fun processInline(command: ByteArray): ByteString {
            check(isCurrent(generation)) { "The Android NFC session is stale" }
            return router.processInline(command)
        }

        fun tryResetInline(): Boolean = isCurrent(generation) && router.tryResetInline()

        suspend fun awaitResponseDelivery(): Boolean =
            withTimeoutOrNull(RESPONSE_DRAIN_TIMEOUT_MILLIS.milliseconds) { responseDelivery.get().await(); true } ?: false

        suspend fun process(command: ByteArray): ByteString {
            check(isCurrent(generation)) { "The Android NFC session is stale" }
            return router.process(command)
        }

        suspend fun close(reason: ProximityCloseReason) {
            responseDelivery.get().complete(Unit)
            completion?.dispose()
            try {
                router.deactivate(reason)
            } finally {
                // A second field can arrive while the reader dismisses its NFC sheet.
                // Keep Android's chooser from covering consent. The generation is already
                // disarmed, so another SELECT gets 6985 and cannot start a new exchange.
                val handingOver = router.conventionalHandoverStarted &&
                    (reason == ProximityCloseReason.PEER_DISCONNECTED || reason == ProximityCloseReason.HANDOVER_COMPLETED)
                if (!handingOver) AndroidNfcForegroundRouteRegistry.release(generation)
            }
        }

        fun disposeParentCompletion() {
            completion?.dispose()
        }
    }

    private val nextGeneration = AtomicLong(1)
    private val active = AtomicReference<Session?>(null)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    suspend fun arm(router: NfcHostApduRouter, parentJob: Job?): Long = arm(CommonRouter(router), parentJob)

    internal suspend fun arm(router: Router, parentJob: Job?): Long {
        val generation = nextGeneration.getAndIncrement()
        if (generation <= 0) throw AndroidNfcGenerationExhaustedException()
        active.get()?.takeIf { it.isClosing }?.released?.await()
        val session = Session(generation, router, parentJob)
        if (!active.compareAndSet(null, session)) {
            session.disposeParentCompletion()
            throw AndroidNfcSessionAlreadyActiveException()
        }
        if (session.isParentCompleted) {
            disarm(generation, ProximityCloseReason.CANCELLED)
            throw CancellationException("The Android NFC host session scope is not active")
        }
        return generation
    }

    fun current(): Session? = active.get()?.takeUnless { it.isClosing }
    fun isCurrent(generation: Long): Boolean = current()?.generation == generation

    fun requestDisarm(generation: Long, reason: ProximityCloseReason) {
        val session = active.get()?.takeIf { it.generation == generation } ?: return
        if (session.beginClose()) cleanupScope.launch { release(session, reason) }
    }

    suspend fun disarm(generation: Long, reason: ProximityCloseReason) {
        val session = active.get()?.takeIf { it.generation == generation } ?: return
        val actualReason = if (reason in setOf(ProximityCloseReason.COMPLETED, ProximityCloseReason.HANDOVER_COMPLETED) &&
            !session.awaitResponseDelivery()
        ) ProximityCloseReason.TIMEOUT else reason
        if (session.beginClose()) release(session, actualReason) else session.released.await()
    }

    internal const val RESPONSE_DRAIN_TIMEOUT_MILLIS: Long = 5_000

    // Stop routing immediately, but retain the generation until foreground routing is released.
    // A wallet close racing field loss must join this same cleanup before another start can win.
    private suspend fun release(session: Session, reason: ProximityCloseReason) = withContext(NonCancellable) {
        try {
            session.close(reason)
        } finally {
            active.compareAndSet(session, null)
            session.released.complete(Unit)
        }
    }

    internal suspend fun resetForTest() {
        try {
            active.get()?.let { disarm(it.generation, ProximityCloseReason.CANCELLED) }
        } finally {
            AndroidNfcForegroundRouteRegistry.resetForTest()
        }
    }
}

private class AndroidNfcSessionAlreadyActiveException : IllegalStateException(
    "An Android NFC host session is already armed",
)

private class AndroidNfcGenerationExhaustedException : IllegalStateException(
    "The Android NFC generation counter is exhausted",
)
