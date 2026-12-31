package id.walt.verifier.mobile

import id.walt.mdoc.proximity.MdocReaderProtocolEngine
import id.walt.mdoc.proximity.ProximityError
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.proximity.ReaderDocumentRequest
import id.walt.mdoc.proximity.ReaderDocumentPolicy
import id.walt.mdoc.proximity.ReaderElementRequest
import id.walt.mdoc.proximity.ReaderPolicies
import id.walt.mdoc.proximity.ReaderPolicyOutcome
import id.walt.mdoc.proximity.ReaderPolicyResult
import id.walt.mdoc.proximity.ReaderProgress
import id.walt.mdoc.proximity.ReaderResponseException
import id.walt.mdoc.proximity.ReaderProtocolException
import id.walt.mdoc.proximity.ReaderProtocolIssue
import id.walt.mdoc.proximity.ReaderResult
import id.walt.mdoc.proximity.ReaderSigningException
import id.walt.mdoc.proximity.ReaderVerdict
import id.walt.mdoc.proximity.mobile.ReaderBleConnection
import id.walt.mdoc.proximity.mobile.ReaderEngagement
import id.walt.mdoc.proximity.mobile.ReaderTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.time.TimeSource

/** Owns one live exchange at a time. Create with the platform createVerifier factory. */
public interface Verifier {
    /** Check permissions and radios without acquiring a connection. */
    @Throws(Throwable::class)
    public suspend fun capabilities(configuration: ProximityVerificationConfiguration): ProximityVerificationCapabilities

    /** Snapshot the request and trust inputs, then start a fresh single-use exchange. */
    @Throws(Throwable::class)
    public suspend fun startProximityVerification(configuration: ProximityVerificationConfiguration): ProximityVerificationSession

    /** Cancel any active exchange, await cleanup and prevent future starts. */
    public suspend fun close()
}

/** The application owns the camera and prompts. Closing the session cancels radio and signing work. */
public interface ProximityVerificationSession {
    /** Last state, including the terminal outcome after cleanup. */
    public val state: StateFlow<ProximityVerificationState>
    /** Reject inputs that do not match the current prompt. */
    public suspend fun dispatch(action: ProximityVerificationAction): ProximityVerificationActionResult
    /** Submit the scanned holder URI. Returns false if no scan was pending. */
    public suspend fun submitQr(payload: String): Boolean
    /** Recheck platform availability after permission or radio changes. */
    public suspend fun retryPrerequisites(): Boolean
    /** Idempotently cancel this exchange and await resource cleanup. */
    public suspend fun close()
}

internal class MobileVerifier(
    private val transport: ReaderTransport,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val credentialStatus: ReaderDocumentPolicy = CredentialStatusPolicy(),
) : Verifier {
    private val lock = Mutex()
    private var closed = false
    private var active: LiveSession? = null

    override suspend fun capabilities(configuration: ProximityVerificationConfiguration): ProximityVerificationCapabilities {
        lock.withLock { check(!closed) { "Verifier closed" } }
        return transport.checkAvailability(configuration)
    }

    override suspend fun startProximityVerification(configuration: ProximityVerificationConfiguration): ProximityVerificationSession =
        lock.withLock {
            check(!closed) { "Verifier closed" }
            check(active == null) { "Verification already active" }
            val engine = configuration.newEngine(credentialStatus)
            val session = LiveSession(
                configuration.engagement, configuration.central, configuration.peripheral, configuration.timeoutSeconds,
                configuration.policies.toSet(),
            )
            active = session
            session.start(dispatcher, transport, engine) { terminal ->
                lock.withLock {
                    active = null
                    session.finish(terminal)
                }
            }
            session
        }

    override suspend fun close(): Unit = withContext(NonCancellable) {
        val session = lock.withLock {
            closed = true
            active
        }
        session?.close()
    }
}

private suspend fun ReaderTransport.checkAvailability(configuration: ProximityVerificationConfiguration) =
    unavailableReason(configuration.engagement == Engagement.NFC, configuration.central, configuration.peripheral).let {
        ProximityVerificationCapabilities(it?.message, it?.code)
    }

private fun ProximityVerificationConfiguration.newEngine(credentialStatus: ReaderDocumentPolicy): MdocReaderProtocolEngine {
    require(central || peripheral) { "Enable at least one reader BLE role" }
    require(timeoutSeconds > 0) { "Timeout must be positive" }
    return MdocReaderProtocolEngine(
        documents.map { doc ->
            ReaderDocumentRequest(doc.docType, doc.elements.map {
                ReaderElementRequest(it.namespace, it.name, it.required, it.intentToRetain)
            })
        },
        issuerRoots.map { it.copyOf() },
        identity?.let { id.walt.mdoc.proximity.ReaderIdentity(it.chain.map { cert -> cert.copyOf() }, it.sign) },
        ReaderPolicies(
            certificateProfile = VerificationPolicy.CERTIFICATE_PROFILE in policies,
            documentValidity = VerificationPolicy.DOCUMENT_VALIDITY in policies,
            issuerJurisdiction = VerificationPolicy.ISSUER_JURISDICTION in policies,
            additional = if (VerificationPolicy.CREDENTIAL_STATUS in policies) listOf(credentialStatus) else emptyList(),
        ),
    )
}

private class LiveSession(
    private val engagement: Engagement,
    private val central: Boolean,
    private val peripheral: Boolean,
    private val timeoutSeconds: Int,
    private val policies: Set<VerificationPolicy>,
) : ProximityVerificationSession {
    private val current = MutableStateFlow(ProximityVerificationState(VerificationPhase.CHECKING_PREREQUISITES))
    override val state = current.asStateFlow()
    private class Prompt(val state: ProximityVerificationState) {
        val reply = CompletableDeferred<ProximityVerificationAction>()
    }
    private val response = MutableStateFlow<Prompt?>(null)
    private lateinit var job: Job
    private var transferSummary: String? = null

    fun finish(terminal: ProximityVerificationState) {
        current.value = terminal
    }

    // Keep the activity-backed transport and signer in the running coroutine only.
    fun start(
        dispatcher: CoroutineDispatcher,
        transport: ReaderTransport,
        engine: MdocReaderProtocolEngine,
        onTerminal: suspend (ProximityVerificationState) -> Unit,
    ) {
        // Enter the cleanup guard before returning a cancellable handle, even on immediate close.
        job = CoroutineScope(dispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
            var terminal = ProximityVerificationState(VerificationPhase.CANCELLED)
            try {
                yield()
                terminal = withTimeoutOrNull(timeoutSeconds * 1000L) { exchange(transport, engine) }
                    ?: failure(VerificationFailure.TIMEOUT, "Verification timed out")
            } catch (_: TimeoutCancellationException) {
                terminal = failure(VerificationFailure.TIMEOUT, "Verification timed out")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ReaderSigningException) {
                terminal = failure(VerificationFailure.SIGNING, "Reader authentication failed")
            } catch (peer: ReaderResponseException) {
                terminal = failure(VerificationFailure.PEER_RESPONSE, "Wallet returned DeviceResponse status ${peer.status}")
            } catch (failure: ReaderProtocolException) {
                terminal = protocolFailure(failure.issue)
            } catch (problem: ProximityException) {
                terminal = exchangeFailure(problem.error)
            } catch (_: Throwable) {
                // Some native parsing providers throw direct Throwable subclasses. Never pass
                // their diagnostics (which can include credential bytes) through the bridge.
                terminal = failure(VerificationFailure.TRANSPORT, "The reader could not complete the exchange")
            } finally {
                withContext(NonCancellable) {
                    response.value = null
                    val summary = transferSummary
                    onTerminal(if (summary == null || terminal.phase == VerificationPhase.CANCELLED) terminal else
                        ProximityVerificationState(
                            terminal.phase, listOfNotNull(terminal.message, summary).joinToString("\n"),
                            terminal.result, terminal.failure,
                        )
                    )
                }
            }
        }
    }

    // Map only known codes to local guidance. Peer and platform messages can contain private data.
    private fun protocolFailure(issue: ReaderProtocolIssue) = failure(VerificationFailure.PROTOCOL, when (issue) {
        ReaderProtocolIssue.ENGAGEMENT -> "The wallet connection details were invalid. Start a new scan or tap."
        ReaderProtocolIssue.SESSION_KEY -> "Couldn’t establish a secure session with the wallet."
        ReaderProtocolIssue.PEER_STATUS -> "The wallet reported a session error. Start a new exchange on both devices."
        ReaderProtocolIssue.ENVELOPE -> "The Bluetooth message was incomplete or malformed. Start a new exchange."
        ReaderProtocolIssue.AUTHENTICATION -> "The response did not authenticate for this session. Start a new exchange."
        ReaderProtocolIssue.DEVICE_RESPONSE -> "The wallet sent a response the reader couldn’t decode."
    })

    private fun exchangeFailure(error: ProximityError): ProximityVerificationState = when (error.code) {
        "truncated_ble_message" -> failure(VerificationFailure.TRANSPORT,
            "The Bluetooth transfer was incomplete. Keep both phones nearby and start a new exchange.")
        "ble_inactivity_timeout" -> failure(VerificationFailure.TIMEOUT,
            "Bluetooth stopped transferring data for 30 seconds. Keep both phones nearby and try again.")
        "ble_receive_overflow" -> failure(VerificationFailure.TRANSPORT,
            "The reader couldn’t keep up with the Bluetooth transfer. Try again with fewer fields.")
        "peer_disconnected" -> failure(VerificationFailure.TRANSPORT,
            "The wallet disconnected before the reader received a complete response.")
        "invalid_gatt_chunk", "invalid_ble_state" -> failure(VerificationFailure.PROTOCOL,
            "The wallet sent an invalid Bluetooth message. Restart sharing on both devices.")
        "invalid_handover" -> failure(VerificationFailure.PROTOCOL,
            "The NFC handover was invalid. Start a new tap or scan a fresh QR code.")
        "nfc_busy" -> failure(VerificationFailure.TRANSPORT,
            "NFC is busy. Separate the phones, close any other NFC sheet and wait a few seconds before trying again.")
        "nfc_timeout" -> failure(VerificationFailure.TIMEOUT,
            "The NFC tap timed out. Start sharing again on the wallet, then retry the tap.")
        "nfc_interrupted", "nfc_command_failed" -> failure(VerificationFailure.TRANSPORT,
            "The NFC tap stopped. Separate the phones, restart NFC sharing in the wallet and try a fresh tap.")
        "ble_service_changed" -> failure(VerificationFailure.TRANSPORT,
            "The wallet closed the selected Bluetooth service. Start a new presentation on both devices.")
        else -> when (error) {
            is ProximityError.Protocol, is ProximityError.Security, is ProximityError.Policy ->
                failure(VerificationFailure.PROTOCOL, "The reader couldn’t validate the exchange.")
            is ProximityError.Transport, is ProximityError.Capability ->
                failure(VerificationFailure.TRANSPORT, "The reader could not complete the exchange")
        }
    }

    private fun failure(kind: VerificationFailure, message: String) =
        ProximityVerificationState(VerificationPhase.FAILED, message, failure = kind)

    private suspend fun prompt(phase: VerificationPhase, message: String? = null): ProximityVerificationAction {
        val pending = Prompt(ProximityVerificationState(phase, message))
        response.value = pending
        current.value = pending.state
        return try {
            pending.reply.await()
        } finally {
            response.value = null
        }
    }

    private suspend fun exchange(
        transport: ReaderTransport,
        engine: MdocReaderProtocolEngine,
    ): ProximityVerificationState {
        while (true) {
            current.value = ProximityVerificationState(VerificationPhase.CHECKING_PREREQUISITES)
            val reason = transport.unavailableReason(engagement == Engagement.NFC, central, peripheral) ?: break
            prompt(VerificationPhase.PREREQUISITES_REQUIRED, reason.message)
        }
        val input = when (engagement) {
            Engagement.QR -> {
                val action = prompt(VerificationPhase.AWAITING_ENGAGEMENT) as ProximityVerificationAction.SubmitQr
                try {
                    ReaderEngagement.fromQr(action.payload)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    return failure(VerificationFailure.INVALID_ENGAGEMENT, "Invalid or unsupported holder QR")
                }
            }
            Engagement.NFC -> {
                current.value = ProximityVerificationState(
                    VerificationPhase.AWAITING_ENGAGEMENT,
                    "Tap the wallet. If prompted, separate the devices, choose and unlock the wallet, then tap again. After handover is confirmed, separate the devices and approve sharing on the wallet.",
                )
                transport.readNfc(central, peripheral)
            }
        }
        current.value = ProximityVerificationState(VerificationPhase.CONNECTING)
        val bytes = input.deviceEngagement
        val handover = input.handover
        val connection = transport.connect(input, central, peripheral)
        val ble = connection as? ReaderBleConnection
        val link = ble?.let {
            val role = if (it.readerIsCentral) "reader central" else "reader peripheral"
            val bearer = if (it.usesL2cap) "L2CAP" else "GATT"
            "$bearer · $role"
        }
        var firstRead: TimeSource.Monotonic.ValueTimeMark? = null
        // run takes ownership of the connection, including on failure and cancellation.
        val result = engine.run(bytes, handover, connection) { progress ->
            if (progress == ReaderProgress.RECEIVING_RESPONSE) firstRead = TimeSource.Monotonic.markNow()
            if (ble != null && transferSummary == null &&
                (progress == ReaderProgress.DECODING_RESPONSE || progress == ReaderProgress.CLOSING)
            ) {
                val elapsed = firstRead?.elapsedNow()?.inWholeMilliseconds
                val unit = if (ble.usesL2cap) "stream reads" else "GATT packets"
                val expected = ble.incompleteFrameBytes?.let { " of $it" }.orEmpty()
                transferSummary = "$link · ${ble.receivedBytes}$expected bytes · ${ble.readCount} $unit" +
                    (elapsed?.let { " · $it ms" } ?: "")
            }
            val phase = when (progress) {
                ReaderProgress.SENDING_REQUEST -> VerificationPhase.SENDING_REQUEST
                ReaderProgress.AWAITING_RESPONSE -> VerificationPhase.AWAITING_RESPONSE
                ReaderProgress.RECEIVING_RESPONSE -> VerificationPhase.RECEIVING_RESPONSE
                ReaderProgress.DECODING_RESPONSE -> VerificationPhase.DECODING_RESPONSE
                ReaderProgress.VERIFYING -> VerificationPhase.VERIFYING
                ReaderProgress.CHECKING_STATUS -> VerificationPhase.CHECKING_STATUS
                ReaderProgress.CLOSING -> VerificationPhase.CLOSING
            }
            val message = when (progress) {
                ReaderProgress.AWAITING_RESPONSE -> "Approve sharing in the wallet. If you already approved, keep both phones nearby while the transfer starts."
                ReaderProgress.RECEIVING_RESPONSE -> link?.let { "$it\n" }.orEmpty() +
                    "Keep both phones nearby until the transfer finishes, even if the wallet says it’s done."
                ReaderProgress.CHECKING_STATUS -> "The issuer’s status service may require an internet connection."
                else -> null
            }
            current.value = ProximityVerificationState(phase, message)
        }
        return ProximityVerificationState(VerificationPhase.COMPLETED, result = result.toMobile(policies))
    }

    override suspend fun dispatch(action: ProximityVerificationAction): ProximityVerificationActionResult {
        if (action == ProximityVerificationAction.Cancel) {
            close()
            return ProximityVerificationActionResult.ACCEPTED
        }
        val pending = response.value ?: return ProximityVerificationActionResult.REJECTED
        if (current.value !== pending.state) return ProximityVerificationActionResult.REJECTED
        val expected = when (pending.state.phase) {
            VerificationPhase.PREREQUISITES_REQUIRED -> action == ProximityVerificationAction.RetryPrerequisites
            VerificationPhase.AWAITING_ENGAGEMENT -> action is ProximityVerificationAction.SubmitQr
            else -> false
        }
        return if (expected && job.isActive && pending.reply.complete(action)) ProximityVerificationActionResult.ACCEPTED
        else ProximityVerificationActionResult.REJECTED
    }

    override suspend fun submitQr(payload: String): Boolean =
        dispatch(ProximityVerificationAction.SubmitQr(payload)) == ProximityVerificationActionResult.ACCEPTED

    override suspend fun retryPrerequisites(): Boolean =
        dispatch(ProximityVerificationAction.RetryPrerequisites) == ProximityVerificationActionResult.ACCEPTED

    override suspend fun close() {
        withContext(NonCancellable) { job.cancelAndJoin() }
    }
}

internal fun ReaderResult.toMobile(enabled: Set<VerificationPolicy>): VerificationResult = VerificationResult(
    when (verdict) {
        ReaderVerdict.VERIFIED -> VerificationVerdict.VERIFIED
        ReaderVerdict.UNTRUSTED -> VerificationVerdict.UNTRUSTED
        ReaderVerdict.INVALID -> VerificationVerdict.INVALID
        ReaderVerdict.INCOMPLETE -> VerificationVerdict.INCOMPLETE
        ReaderVerdict.DECLINED -> VerificationVerdict.DECLINED
        ReaderVerdict.INDETERMINATE -> VerificationVerdict.INDETERMINATE
    },
    documents.map { doc ->
        VerifiedDocument(doc.docType, doc.trusted, doc.authentication, doc.elements.map {
            VerifiedElement(it.namespace, it.name, it.source, it.valueCbor, it.signedName, it.ageOver)
        })
    },
    failedCheck,
    policies.toMobile(enabled),
    revocationChecked,
)

/** Report every known policy for each presented document so an omitted one is visible as skipped. */
private fun List<ReaderPolicyResult>.toMobile(enabled: Set<VerificationPolicy>): List<PolicyResult> = groupBy { it.docType }.flatMap { (docType, results) ->
    VerificationPolicy.entries.map { policy ->
        val result = results.firstOrNull { it.policy == policy.id }
        PolicyResult(
            docType, policy,
            when (result?.outcome) {
                ReaderPolicyOutcome.PASSED -> PolicyOutcome.PASSED
                ReaderPolicyOutcome.FAILED -> PolicyOutcome.FAILED
                ReaderPolicyOutcome.NOT_APPLICABLE -> PolicyOutcome.NOT_APPLICABLE
                ReaderPolicyOutcome.UNAVAILABLE -> PolicyOutcome.UNAVAILABLE
                ReaderPolicyOutcome.SKIPPED, null -> PolicyOutcome.SKIPPED
            },
            result?.detail ?: "disabled".takeIf { policy !in enabled },
        )
    }
}
