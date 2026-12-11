package id.walt.wallet2.mobile.proximity

import kotlinx.coroutines.flow.StateFlow

/** User or host action accepted by a proximity session. */
public sealed interface ProximityAction {
    /**
     * Approves the current immutable review with the exact [submission].
     *
     * @constructor Pair the exact review ID shown to the holder with the choices they approved. Dispatch the
     * action to the same session.
     */
    public data class Approve(
        /** Identity of the review the holder approved. */
        public val reviewId: ProximityReviewId,
        /** Holder-approved credential and disclosure choices. */
        public val submission: ProximitySubmission,
    ) :
        ProximityAction

    /**
     * Declines the current review and terminates the session without disclosure.
     *
     * @constructor Use the current review ID to refuse this request. Declining cannot undo earlier disclosures.
     */
    public data class Decline(
        /** Identity of the review the holder declined. */
        public val reviewId: ProximityReviewId,
    ) : ProximityAction

    /** Cancels the active session and releases its resources. */
    public data object Cancel : ProximityAction

    /** Rechecks side-effect-free prerequisites after host remediation. */
    public data object RetryPrerequisites : ProximityAction

    /**
     * Reports the privacy-safe outcome of a requested host remediation.
     *
     * @constructor Report only the action and its outcome. Recheck prerequisites before assuming the route is
     * usable.
     */
    public data class ReportRemediation(
        /** Remediation action whose outcome is being reported. */
        public val action: ProximityRemediationAction,
        /** Privacy-safe outcome reported by the host. */
        public val result: ProximityHostActionResult,
    ) : ProximityAction
}

/** Privacy-safe outcome of a system surface performed by the host application. */
public enum class ProximityHostActionResult {
    /** The host completed the requested action. Recheck prerequisites to see whether it worked. */
    Completed,
    /** The user or host dismissed the action before completion. */
    Cancelled,
    /** The host could not complete the requested remediation. */
    Failed,
}

/** Prepared engagement presented by the host UI. */
public sealed interface ProximityEngagement {
    /**
     * ISO mdoc device-engagement URI for QR rendering.
     *
     * @constructor Supply the complete engagement URI beginning with `mdoc:`. Encode it unchanged in the QR
     * code.
     */
    public data class Qr(
        /** Complete `mdoc:` URI that the host must encode without transformation. */
        public val payload: String,
    ) : ProximityEngagement {
        init { require(payload.startsWith("mdoc:")) }
    }

    /** NFC engagement prepared by the platform transport. */
    public data object Nfc : ProximityEngagement
}

/**
 * One protected-key operation required by a frozen approved document response.
 *
 * @constructor Identify the reviewed document by its zero-based index and nonblank credential ID. Preserve the
 * approved authentication method.
 */
public data class ProximityHolderAuthorizationRequest(
    /** Zero-based index of the reviewed document request requiring key authorization. */
    public val requestIndex: Int,
    /** Credential whose protected holder key will be used. */
    public val credentialId: String,
    /** Frozen signature or MAC operation. */
    public val deviceAuthentication: ProximityDeviceAuthenticationMethod,
) {
    init {
        require(requestIndex >= 0 && credentialId.isNotBlank())
    }
}

/**
 * Exact holder-key authorization context for a frozen approved submission.
 *
 * @constructor Keep the consumed review ID and positive exchange number with one or more operations, at most one
 * per document index.
 */
public data class ProximityHolderAuthorization(
    /** Identity of the consumed review whose accepted choices require key authorization. */
    public val reviewId: ProximityReviewId,
    /** One-based exchange whose approved response requires key authorization. */
    public val exchange: Int,
    /** Protected-key operations required by the approved response. */
    public val requests: List<ProximityHolderAuthorizationRequest>,
) {
    init {
        require(exchange > 0 && requests.isNotEmpty())
        require(requests.distinctBy { it.requestIndex }.size == requests.size)
    }
}

/** Deterministic result of dispatching an action. */
public sealed interface ProximityActionResult {
    /** The action was legal for the current state and was accepted exactly once. */
    public data object Accepted : ProximityActionResult

    /**
     * The action was illegal, stale, or invalid and had no side effects.
     *
     * @constructor Return the reason the action had no effect. Read the current state before choosing another
     * action.
     */
    public data class Rejected(
        /** Stable reason the action was rejected. */
        public val error: ProximityError,
    ) :
        ProximityActionResult
}

/** Public Wallet SDK session state; each variant carries only data valid for that phase. */
public sealed interface ProximityState {
    /**
     * Prerequisites are being evaluated or require host remediation.
     *
     * @constructor Expose the latest capability check so the host can resolve missing prerequisites and retry.
     */
    public data class CheckingPrerequisites(
        /** Latest side-effect-free prerequisite snapshot. */
        public val capabilities: ProximityCapabilities,
    ) : ProximityState

    /**
     * Session material and selected transports are being prepared.
     *
     * @constructor Identify the profile fixed for this session while the wallet prepares engagement and
     * transport.
     */
    public data class Preparing(
        /** Profile frozen for this single-use session. */
        public val profile: ProximityProfile,
    ) : ProximityState

    /**
     * Engagement data is ready for presentation to the reader.
     *
     * @constructor Supply at least one prepared engagement, at most one per method, for the host to present.
     */
    public data class EngagementReady(
        /** Prepared engagement methods the host may present. */
        public val engagements: List<ProximityEngagement>,
    ) : ProximityState {
        init { require(engagements.isNotEmpty() && engagements.distinctBy { it::class }.size == engagements.size) }
    }

    /**
     * The reader has consumed engagement data and transport connection is in progress.
     *
     * @constructor Keep one entry per active engagement method while the reader connects. The list must be
     * nonempty.
     */
    public data class Connecting(
        /** Engagement methods that initiated the connection attempt. */
        public val engagements: List<ProximityEngagement>,
    ) : ProximityState {
        init { require(engagements.isNotEmpty() && engagements.distinctBy { it::class }.size == engagements.size) }
    }

    /**
     * Transport is connected and awaiting the next device request.
     *
     * @constructor Identify the next expected exchange, counting from one on this connection.
     */
    public data class AwaitingRequest(
        /** One-based exchange number expected next. */
        public val exchange: Int,
    ) : ProximityState {
        init { require(exchange > 0) }
    }

    /**
     * An immutable request snapshot requires explicit holder consent.
     *
     * @constructor Present the exact review and why consent is needed. A changed prepared request needs a new
     * decision.
     */
    public data class ReviewRequired(
        /** Exact review snapshot to render and approve or decline. */
        public val review: ProximityReview,
        /** Explains why an earlier prepared approval could not be used. */
        public val reason: ProximityReviewReason = ProximityReviewReason.RequestReceived,
    ) :
        ProximityState

    /**
     * Connection ended without disclosure. Review this verified request before explicitly preparing a new connection.
     *
     * @constructor Provide the plan to review before reconnecting. This connection ended without sharing the
     * requested data.
     */
    public data class PreparationRequired(
        /** Verified request to review and explicitly approve before reconnecting. */
        public val plan: ProximitySharingPlan,
        /** Whether this is the initial request or a change from the earlier prepared approval. */
        public val reason: ProximityReviewReason = ProximityReviewReason.RequestReceived,
    ) : ProximityState

    /**
     * The approved response is awaiting protected holder-key authorization.
     *
     * @constructor Keep the already approved selection fixed while the holder authorizes these key operations.
     */
    public data class AuthorizingHolderKey(
        /** Exact protected-key operations frozen by holder consent. */
        public val authorization: ProximityHolderAuthorization,
    ) : ProximityState

    /**
     * The approved and authorized response is being sent.
     *
     * @constructor Identify the one-based exchange being sent. This state can precede a delivery failure.
     */
    public data class SendingResponse(
        /** One-based exchange number being answered. */
        public val exchange: Int,
    ) : ProximityState {
        init { require(exchange > 0) }
    }

    /**
     * One response completed and the session remains open for another request.
     *
     * @constructor Report the positive number of completed exchanges while keeping this connection open.
     */
    public data class AwaitingNextRequest(
        /** Number of exchanges completed successfully. */
        public val completedExchanges: Int,
    ) : ProximityState {
        init { require(completedExchanges > 0) }
    }

    /**
     * Session termination is being sent after the final exchange.
     *
     * @constructor Identify the one-based final exchange while the wallet closes the connection.
     */
    public data class Terminating(
        /** One-based exchange number after which termination occurs. */
        public val exchange: Int,
    ) : ProximityState {
        init { require(exchange > 0) }
    }

    /**
     * Matching could not satisfy the final request; its original requested information is retained.
     * No credential data was shared for this request. Earlier exchanges may already have shared data.
     *
     * @constructor Pair the one-based final exchange with the original unmatched request. Earlier exchanges may
     * already have disclosed data.
     */
    public data class NoData(
        /** One-based final request exchange number. */
        public val exchange: Int,
        /** Required original requested-document context for this unmatched request. */
        public val unsatisfiedRequest: ProximityUnsatisfiedRequest,
    ) : ProximityState {
        init { require(exchange > 0) }
    }

    /**
     * Session reached a normal terminal state after disclosure or holder decline.
     *
     * @constructor Report the positive number of handled requests and whether the last was declined. An optional
     * local receipt leaves reader acceptance unknown.
     */
    public data class Completed(
        /** Number of requests handled before termination. */
        public val exchanges: Int,
        /** Whether the holder declined the final reviewed request. */
        public val declined: Boolean,
        /** Receipt for the final exchange only. See [ProximitySession.delivery] for all local handoffs. */
        public val receipt: ProximitySharingReceipt? = null,
    ) :
        ProximityState {
        init { require(exchanges > 0) }
    }

    /** Local cancellation was requested. Await [ProximitySession.close] and check [ProximitySession.delivery]. */
    public data object Cancelled : ProximityState

    /**
     * Session terminated because of a stable Wallet SDK failure.
     *
     * @constructor Report the terminal failure. Start a new session if its recovery guidance permits another
     * attempt.
     */
    public data class Failed(
        /** Display-safe terminal failure. */
        public val error: ProximityError,
    ) : ProximityState
}

/** Legal host actions derived exclusively from the current session state. */
public val ProximityState.legalActions: Set<ProximityActionType>
    get() = when (this) {
        is ProximityState.CheckingPrerequisites -> setOf(
            ProximityActionType.RetryPrerequisites,
            ProximityActionType.ReportRemediation,
            ProximityActionType.Cancel,
        )
        is ProximityState.ReviewRequired -> setOf(
            ProximityActionType.Approve,
            ProximityActionType.Decline,
            ProximityActionType.Cancel,
        )
        is ProximityState.Preparing,
        is ProximityState.EngagementReady,
        is ProximityState.Connecting,
        is ProximityState.AwaitingRequest,
        is ProximityState.AuthorizingHolderKey,
        is ProximityState.SendingResponse,
        is ProximityState.AwaitingNextRequest -> setOf(ProximityActionType.Cancel)
        is ProximityState.Terminating,
        is ProximityState.PreparationRequired,
        is ProximityState.Completed,
        is ProximityState.NoData,
        ProximityState.Cancelled,
        is ProximityState.Failed -> emptySet()
    }

/** Action kinds used for state-derived UI affordances without constructing an action payload. */
public enum class ProximityActionType {
    /** The current review accepts an explicit selection tied to its review ID. */
    Approve,
    /** The holder can reject the current review without sharing its data. */
    Decline,
    /** The host can end the active session and release its resources. */
    Cancel,
    /** The host can request a fresh capability check after remediation. */
    RetryPrerequisites,
    /** The host can report the outcome of a requested system action. */
    ReportRemediation,
}

/** Engagement that actually won the reader connection. */
public enum class ProximityEngagementMethod {
    /** The reader started the connection using the displayed QR code. */
    Qr,
    /** The reader started the connection by NFC handover. Retrieval may use a different bearer. */
    Nfc,
}

/** Bearer actually carrying the connected session. */
public enum class ProximityTransport {
    /** The session carries device messages over Bluetooth Low Energy. */
    BluetoothLowEnergy,
    /** The session exchanges messages over the NFC channel. */
    Nfc,
    /** The session uses a Wi-Fi Aware connection for retrieval. */
    WifiAware,
}

/**
 * Actual connected route, independent of the methods configured or advertised.
 *
 * @constructor Report the winning engagement separately from the bearer carrying the latest message.
 */
public data class ProximityConnectedRoute(
    /** Engagement that won the reader connection. */
    public val engagement: ProximityEngagementMethod,
    /** Bearer of the last received message, or the initial connection before any message. */
    public val transport: ProximityTransport,
)

/** Single-use, wallet-owned proximity presentation session. */
public interface ProximitySession {
    /** Winning route once connected; remains available through review and termination. */
    public val connectedRoute: ProximityConnectedRoute? get() = null

    /** Most recent request eligible for explicit preparation. Never authorizes disclosure by itself. */
    public val sharingPlan: ProximitySharingPlan? get() = null

    /**
     * Local handoffs and any uncertain send. Read again after [close], even on cancellation,
     * refusal, no match or failure. Earlier exchanges may have disclosed data.
     */
    public val delivery: ProximityDelivery get() = ProximityDelivery(emptyList(), null)

    /** Latest state and legal actions. Slow observers may skip phases. Use [delivery] for disclosure history. */
    public val state: StateFlow<ProximityState>

    /** Dispatches one state-bound action. Illegal or stale actions are rejected without side effects. */
    public suspend fun dispatch(action: ProximityAction): ProximityActionResult

    /**
     * For approval, map each selected wallet credential ID to the cached `advisoryRevision` shown to
     * the holder. The wallet checks those revisions without requesting fresh status. Other actions
     * follow [dispatch]. Observe [state] for the eventual outcome even when dispatch succeeds.
     *
     * @throws UnsupportedOperationException if the session implementation has no status review support.
     */
    public suspend fun dispatchStatusReviewed(action: ProximityAction, reviewedStatus: Map<String, String>): ProximityActionResult =
        throw UnsupportedOperationException("Status-reviewed proximity dispatch is unavailable")

    /** Cancels active work and waits for cleanup and wallet admission to be released. Await this even
     * after a terminal state before restarting or switching accounts. Repeated calls wait for the same cleanup. */
    public suspend fun close()
}
