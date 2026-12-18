package id.walt.mdoc.proximity.mobile

import kotlinx.io.bytestring.ByteString
import id.walt.mdoc.proximity.ProximityCloseReason
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.proximity.ProximityConnection
import id.walt.mdoc.proximity.ProximityTransportKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * One command reply. Pass [bytes] unchanged to the platform, then call [delivered].
 * On failure deactivate the owning router instead. Keep command processing and writes in order.
 */
public class NfcHostResponse internal constructor(
    /** Complete encoded response APDU, including the status word. */
    public val bytes: ByteString,
    private val delivery: CompletableDeferred<Result<Unit>>? = null,
) {
    /**
     * Confirms this local write once. Only the last fragment completes a message.
     * A platform accepting bytes gives no assurance of reader receipt or verification.
     */
    public fun delivered() { delivery?.complete(Result.success(Unit)) }
}

/** One of the three ISO mdoc applications routed through a single host-card session. */
internal enum class NfcHostApplication { ENGAGEMENT, RETRIEVAL, NFC_V2 }

/**
 * Routes APDUs to the walt-owned common state machines.
 *
 * The platform adapters own response delivery. This router retains application selection and
 * serializes APDU processing, including handover callbacks and exchanges with the holder engine.
 */
public class NfcHostApduRouter internal constructor(
    private val engagement: NfcEngagementApduProcessor?,
    private val retrieval: NfcRetrievalApduProcessor?,
    private val nfcV2: NfcV2ApduProcessor?,
    private val canSelectApplication: suspend (NfcHostApplication) -> Boolean = { true },
    private val onApplicationSelected: suspend (NfcHostApplication) -> Unit = {},
    private val onDeactivated: suspend (ProximityCloseReason) -> Unit = {},
) {
    internal val retrievalConnection: NfcApduProximityConnection = NfcApduProximityConnection()
    internal val nfcV2Connection: NfcApduProximityConnection = NfcApduProximityConnection()

    @Volatile
    private var selectedApplication: NfcHostApplication? = null
    private val processMutex = Mutex()
    private val deactivationMutex = Mutex()
    @Volatile
    private var deactivated = false

    init {
        require(engagement != null || retrieval != null || nfcV2 != null) {
            "An NFC host router requires at least one application"
        }
    }

    /**
     * Processes one encoded command APDU and returns the complete encoded response APDU.
     *
     * Returning the reply counts as handoff to this caller. Hosts that write asynchronously
     * or can report a platform write error should use [processForDelivery] instead.
     * Calls are serialized. A command received after deactivation is rejected with
     * `CONDITIONS_NOT_SATISFIED` and cannot revive the session.
     */
    public suspend fun process(encodedCommand: ByteArray): ByteString =
        processForDelivery(encodedCommand).also { it.delivered() }.bytes

    /**
     * Processes one command without assuming the platform accepted its response. Report each
     * successful write with [NfcHostResponse.delivered] before the next command. Call [deactivate]
     * on loss, write failure or abandonment so a pending holder send fails promptly.
     */
    public suspend fun processForDelivery(encodedCommand: ByteArray): NfcHostResponse = processForDelivery(encodedCommand) {}

    internal suspend fun processForDelivery(
        encodedCommand: ByteArray,
        beforeHandover: suspend () -> Unit,
    ): NfcHostResponse = processMutex.withLock {
        if (isDeactivated()) {
            return@withLock status(NfcStatusWord.CONDITIONS_NOT_SATISFIED)
        }
        val decoded = runCatching { NfcCommandApdu.decode(encodedCommand) }.getOrNull()
        val isApplicationSelection = decoded?.isSelectByName() == true
        val selection = decoded?.selectedApplication()
        if (isApplicationSelection && selection == null) return@withLock status(NfcStatusWord.FILE_NOT_FOUND)
        val application = selection ?: selectedApplication
            ?: return@withLock status(NfcStatusWord.CONDITIONS_NOT_SATISFIED)
        if (selection != null && !canSelectApplication(selection)) {
            return@withLock status(NfcStatusWord.CONDITIONS_NOT_SATISFIED)
        }
        if (isDeactivated()) return@withLock status(NfcStatusWord.CONDITIONS_NOT_SATISFIED)
        // A command-chain acknowledgement or a repeated SELECT can also return 9000.
        // Only a response to a holder request or its GET RESPONSE continuation can finish a send.
        var carriesResponse = decoded?.instruction?.toInt() == 0xc0
        val response = when (application) {
            NfcHostApplication.ENGAGEMENT -> ByteString(
                requireNotNull(engagement) { "NFC engagement application is unavailable" }
                    .process(encodedCommand, beforeHandover)
            )
            NfcHostApplication.RETRIEVAL -> when (
                val result = requireNotNull(retrieval) { "NFC retrieval application is unavailable" }
                    .process(encodedCommand)
            ) {
                is NfcRetrievalApduResult.Response -> result.encoded
                is NfcRetrievalApduResult.Request -> retrievalConnection.exchange(
                    result.identifier,
                    result.sessionMessage,
                    retrieval::cancelPendingResponse,
                ) { identifier, message -> retrieval.completeResponse(identifier, message).toByteArray() }
                    .also { carriesResponse = true }
            }
            NfcHostApplication.NFC_V2 -> when (
                val result = requireNotNull(nfcV2) { "NFCv2 application is unavailable" }.process(encodedCommand)
            ) {
                is NfcV2ApduResult.Response -> result.encoded
                is NfcV2ApduResult.Request -> nfcV2Connection.exchange(
                    result.identifier,
                    result.sessionMessage,
                    nfcV2::cancelPendingResponse,
                ) { identifier, message -> nfcV2.completeResponse(identifier, message).toByteArray() }
                    .also { carriesResponse = true }
            }
        }
        val success = NfcResponseApdu.decode(response.toByteArray()).statusWord == NfcStatusWord.SUCCESS
        if (selection != null && success) {
            if (isDeactivated()) return@withLock status(NfcStatusWord.CONDITIONS_NOT_SATISFIED)
            selectedApplication = selection
            onApplicationSelected(selection)
        }
        val delivery = if (!success || !carriesResponse) null else when (application) {
            NfcHostApplication.RETRIEVAL -> retrievalConnection.delivery
            NfcHostApplication.NFC_V2 -> nfcV2Connection.delivery
            NfcHostApplication.ENGAGEMENT -> null
        }
        NfcHostResponse(response, delivery)
    }

    /**
     * Whether losing the NFC field now can be survived: at most the engagement application has
     * been selected, and the reader has not yet committed to a handover. Readers commonly select
     * the application, drop the field for a few milliseconds and reconnect for the real exchange,
     * so ending the session on that first field loss makes NFC engagement fail with them.
     */
    internal val resumableAfterFieldLoss: Boolean
        get() = !deactivated && engagement != null && !engagement.handoverStarted &&
            selectedApplication.let { it == null || it == NfcHostApplication.ENGAGEMENT }

    /**
     * Clears idle per-field state before the next framework command arrives. Returns false if
     * processing is in flight or the session can no longer resume.
     */
    public fun tryResetAfterFieldLoss(): Boolean {
        if (!processMutex.tryLock()) return false
        return try {
            if (!resumableAfterFieldLoss) return false
            selectedApplication = null
            engagement?.deactivate()
            true
        } finally {
            processMutex.unlock()
        }
    }

    /**
     * Whether the reader has read the complete Handover Select for a non-NFC bearer.
     * The host must also have sent the final APDU response before treating field loss as success.
     */
    public suspend fun canCompleteHandoverOnFieldLoss(): Boolean {
        if (!processMutex.tryLock()) return false
        return try {
            !deactivated && selectedApplication == NfcHostApplication.ENGAGEMENT &&
                engagement?.handoverSelectRead == true &&
                (retrieval == null || !canSelectApplication(NfcHostApplication.RETRIEVAL))
        } finally {
            processMutex.unlock()
        }
    }

    /** Invalidates all in-flight callbacks and requires fresh application selection. */
    public suspend fun deactivate(reason: ProximityCloseReason = ProximityCloseReason.PEER_DISCONNECTED) {
        val firstDeactivation = deactivationMutex.withLock {
            if (deactivated) false else true.also { deactivated = true }
        }
        if (!firstDeactivation) return
        var connectionFailure: Throwable? = null
        try {
            try {
                retrievalConnection.close(reason)
            } catch (failure: Throwable) {
                connectionFailure = failure
            }
            try {
                nfcV2Connection.close(reason)
            } catch (failure: Throwable) {
                if (connectionFailure == null) connectionFailure = failure
            }
            processMutex.withLock {
                selectedApplication = null
                engagement?.deactivate()
                retrieval?.deactivate()
                nfcV2?.deactivate()
            }
            connectionFailure?.let { throw it }
        } finally {
            onDeactivated(reason)
        }
    }

    internal val conventionalHandoverStarted: Boolean
        get() = engagement?.handoverStarted == true

    private suspend fun isDeactivated(): Boolean = deactivationMutex.withLock { deactivated }

    private fun NfcCommandApdu.isSelectByName(): Boolean =
        cla == 0.toUByte() && instruction == 0xa4.toUByte() &&
            parameter1 == 0x04.toUByte()

    private fun NfcCommandApdu.selectedApplication(): NfcHostApplication? {
        if (!isSelectByName()) return null
        return when {
            data == MdocNfcAid.NDEF_APPLICATION && engagement != null -> NfcHostApplication.ENGAGEMENT
            data == MdocNfcAid.DATA_TRANSFER && retrieval != null -> NfcHostApplication.RETRIEVAL
            data == MdocNfcAid.NFC_V2 && nfcV2 != null -> NfcHostApplication.NFC_V2
            else -> null
        }
    }

    private fun status(word: UShort): NfcHostResponse =
        NfcHostResponse(ByteString(NfcResponseApdu(statusWord = word).encode()))
}

/** Message-level connection backed by one NFC ENVELOPE/response exchange at a time. */
internal class NfcApduProximityConnection : ProximityConnection {
    override val kind: ProximityTransportKind = ProximityTransportKind.NFC

    private class PendingExchange(
        val identifier: ULong,
        val cancel: (ULong) -> Unit,
        val complete: (ULong, ByteArray) -> ByteArray,
        val response: CompletableDeferred<ByteString>,
    )

    private val incoming = Channel<ByteString>(capacity = 1)
    private val mutex = Mutex()
    private val pendingExchanges = ArrayDeque<PendingExchange>()
    private class Outgoing(val bytes: ByteString) {
        val delivered = CompletableDeferred<Result<Unit>>()
    }
    private var queuedResponse: Outgoing? = null
    @Volatile
    internal var delivery: CompletableDeferred<Result<Unit>>? = null
        private set
    private var closed = false
    private val closure = CompletableDeferred<ProximityCloseReason>()

    override suspend fun awaitClosed(): ProximityCloseReason = closure.await()

    internal suspend fun exchange(
        identifier: ULong,
        message: ByteString,
        cancel: (ULong) -> Unit,
        complete: (ULong, ByteArray) -> ByteArray,
    ): ByteString {
        val response = CompletableDeferred<ByteString>()
        val pending = PendingExchange(identifier, cancel, complete, response)
        val queued = mutex.withLock {
            check(!closed) { "NFC connection is closed" }
            queuedResponse?.also {
                queuedResponse = null
                delivery = it.delivered
            } ?: run {
                pendingExchanges.addLast(pending)
                null
            }
        }
        try {
            incoming.send(ByteString(message.toByteArray()))
            queued?.let { complete(pending, it) }
            return response.await()
        } catch (cancelled: CancellationException) {
            val owned = mutex.withLock {
                val active = response.isActive && pendingExchanges.remove(pending)
                response.cancel(cancelled)
                active
            }
            if (owned) pending.cancel(pending.identifier)
            throw cancelled
        } catch (failure: Throwable) {
            val owned = mutex.withLock {
                response.isActive && pendingExchanges.remove(pending)
            }
            if (owned) pending.cancel(pending.identifier)
            throw failure
        }
    }

    override suspend fun receive(): ByteString? = incoming.receiveCatching().getOrNull()

    override suspend fun send(message: ByteString) {
        stage(message, allowQueue = false).await().getOrThrow()
    }

    /** A duplicate NFCv2 request may arrive after the alternate bearer supplied the request. */
    internal suspend fun sendOrQueueHybridResponse(message: ByteString) = stage(message, allowQueue = true)

    private suspend fun stage(message: ByteString, allowQueue: Boolean): CompletableDeferred<Result<Unit>> {
        val outgoing = Outgoing(message)
        val pending = mutex.withLock {
            check(!closed) { "NFC connection is closed" }
            pendingExchanges.removeFirstOrNull().also {
                if (it != null) delivery = outgoing.delivered
                else {
                    require(allowQueue) { "No NFC reader request is awaiting a response" }
                    check(queuedResponse == null) { "Only one NFCv2 response may wait for a duplicate NFC request" }
                    queuedResponse = outgoing
                }
            }
        }
        pending?.let { complete(it, outgoing) }
        return outgoing.delivered
    }

    override suspend fun close(reason: ProximityCloseReason) {
        val pending = mutex.withLock {
            if (closed) return
            closed = true
            closure.complete(reason)
            val failure = Result.failure<Unit>(ProximityException(ProximityError.Transport(
                "nfc_delivery_interrupted", "The NFC response may be incomplete. Check the reader before sharing again.",
            )))
            delivery?.complete(failure)
            queuedResponse?.delivered?.complete(failure)
            queuedResponse = null
            pendingExchanges.toList().also { pendingExchanges.clear() }
        }
        incoming.close()
        pending.forEach {
            it.cancel(it.identifier)
            it.response.completeExceptionally(
                IllegalStateException("NFC connection closed before the holder response was produced")
            )
        }
    }

    private fun complete(pending: PendingExchange, message: Outgoing) {
        try {
            check(
                pending.response.complete(
                    ByteString(pending.complete(pending.identifier, message.bytes.toByteArray()))
                )
            ) { "The NFC reader exchange was completed concurrently" }
        } catch (failure: Throwable) {
            pending.cancel(pending.identifier)
            message.delivered.complete(Result.failure(failure))
            pending.response.completeExceptionally(failure)
            throw failure
        }
    }
}
