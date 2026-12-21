package id.walt.mdoc.proximity

import kotlinx.io.bytestring.ByteString
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope

/** Retrieval bearer, independent of the engagement mode. */
enum class ProximityTransportKind {
    /** Bluetooth Low Energy retrieval over a negotiated bearer. */
    BLE,
    /** Reader commands and holder replies exchanged over NFC. */
    NFC,
    /** Local Wi-Fi Aware data path negotiated for this session. */
    WIFI_AWARE,
}

/**
 * Stable identity for one prepared bearer; several bearers may have the same [ProximityTransportKind].
 *
 * @constructor Choose a nonblank identifier distinct within this transport race.
 */
data class PreparedTransportId(
    /** Local identifier. Different instances of a bearer kind need different values. */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "A prepared transport identifier must not be blank" }
    }
}

/** How the reader obtains the engagement, independent of the retrieval bearer. */
sealed interface MdocEngagementMode {
    /** QR engagement. */
    data object Qr : MdocEngagementMode
    /** NFC engagement, possibly followed by another bearer. */
    data object Nfc : MdocEngagementMode
}

/**
 * Four independent support dimensions; callers must not collapse these to one optimistic Boolean.
 *
 * @constructor Select only supported, permitted and available bearers. Give a reason only when unavailable.
 */
data class ProximityCapability(
    /** A provider implements this bearer. */
    val implemented: Boolean,
    /** The active profile permits this bearer. */
    val profilePermitted: Boolean,
    /** Current permissions, platform and radio state permit preparation. */
    val runtimeAvailable: Boolean,
    /** The session selected this available bearer. */
    val sessionSelected: Boolean = false,
    /** Reason a prerequisite failed, when known. */
    val unavailableReason: ProximityError? = null,
) {
    init {
        require(!sessionSelected || implemented && profilePermitted && runtimeAvailable) {
            "Only an implemented, profile-permitted, runtime-available transport can be selected"
        }
        require(unavailableReason == null || !implemented || !profilePermitted || !runtimeAvailable) {
            "An implemented, profile-permitted, runtime-available transport cannot carry an unavailable reason"
        }
    }

    /** All prerequisites pass and the session selected this bearer. */
    val mayPrepare: Boolean get() = implemented && profilePermitted && runtimeAvailable && sessionSelected
}

/**
 * Inputs for probing or preparing one engagement.
 *
 * @constructor Supply a positive transport message limit.
 */
data class EngagementContext(
    /** Profile governing method selection. */
    val profile: MdocProximityProfile,
    /** Maximum bytes per complete transport message. Session and plaintext limits also apply. */
    val maximumMessageBytes: Int,
    /** How the reader will discover this bearer. */
    val engagementMode: MdocEngagementMode,
) {
    init {
        require(maximumMessageBytes > 0)
    }
}

/** Probes and prepares one independently identifiable retrieval bearer. */
interface ProximityTransportProvider {
    /** Bearer technology this provider offers. */
    val kind: ProximityTransportKind
    /** Override the default kind-based identifier when preparing several bearers of the same kind. */
    val id: PreparedTransportId get() = PreparedTransportId(kind.name)

    /** Reports this provider's support dimensions without preparing radio resources. */
    suspend fun capability(context: EngagementContext): ProximityCapability

    /**
     * Prepares one session-scoped listener. Cancelling [sessionScope] must make every pending
     * provider operation complete and release resources; [PreparedTransport.close] remains the
     * authoritative idempotent cleanup operation.
     */
    suspend fun prepare(context: EngagementContext, sessionScope: CoroutineScope): PreparedTransport
}

/** A validated method or capability offered by a reader during NFC handover. */
sealed interface ReaderSelectedTransportOffer {
    /**
     * A complete retrieval method, including reader-owned endpoint parameters when applicable.
     *
     * @constructor Retain a snapshot of the proposed method.
     */
    class Method(value: DeviceRetrievalMethod) : ReaderSelectedTransportOffer {
        private val owned = value.snapshot()
        /** Detached copy of the offered method and parameters. */
        val value: DeviceRetrievalMethod get() = owned.snapshot()
        /** Compares the retained method including its parameters. */
        override fun equals(other: Any?): Boolean = other is Method && owned == other.owned
        /** Hash consistent with method equality. */
        override fun hashCode(): Int = owned.hashCode()
    }

    /** Conventional Handover offer allowing the holder to publish its own BLE peripheral endpoint. */
    data object BlePeripheralServer : ReaderSelectedTransportOffer
}

/**
 * Optional provider boundary for retrieval selected only after the NFC reader's handover offer.
 * Static and QR engagement continue to use [ProximityTransportProvider.prepare].
 */
interface ReaderSelectedTransportProvider : ProximityTransportProvider {
    /**
     * Returns whether this provider can derive one holder endpoint from [offer] without preparing
     * radio resources. Combined BLE methods are narrowed according to the provider's configured
     * holder roles; a reader-owned endpoint must retain its exact parameters.
     */
    fun acceptsReaderOffer(offer: ReaderSelectedTransportOffer): Boolean

    /**
     * Prepares the single endpoint selected from [offer]. This operation initializes or publishes
     * the endpoint only; it must not wait for the reader to connect because the NFC handover is
     * still waiting for the selected method.
     */
    suspend fun prepareReaderSelected(
        offer: ReaderSelectedTransportOffer,
        context: EngagementContext,
        sessionScope: CoroutineScope,
    ): PreparedTransport
}

/** Session-owned bearer ready to advertise. Close it even when another bearer wins. */
interface PreparedTransport {
    /** Prepared bearer technology. */
    val kind: ProximityTransportKind
    /** Identifier matching the provider that prepared this bearer. */
    val id: PreparedTransportId get() = PreparedTransportId(kind.name)
    /** Exact retrieval method and parameters to advertise. */
    val connectionMethod: DeviceRetrievalMethod
    /** Awaits one connection. Cancellation must not leak a subsequently delivered connection. */
    suspend fun awaitConnection(): ProximityConnection
    /** Idempotently closes the listener and any connection returned by [awaitConnection]. */
    suspend fun close(reason: ProximityCloseReason)
}

/** Ordered exchange of complete session messages on a selected bearer. */
interface ProximityConnection {
    /**
     * Bearer of the most recently delivered incoming message, or the initial connection bearer
     * before the first message. A hybrid updates this only when [receive] conveys a new message;
     * selecting or connecting an alternate bearer does not establish that it carried any data.
     */
    val kind: ProximityTransportKind

    /**
     * Awaits the first observed closure without consuming messages or starting an I/O timeout.
     *
     * Implementations report local closure and platform-observed peer loss even while no receive is
     * pending. A hybrid connection ends only when no bearer can continue. Cancelling this wait must
     * neither close the connection nor cancel other waiters; subsequent calls return the same reason.
     */
    suspend fun awaitClosed(): ProximityCloseReason

    /** Receives one complete protocol message, or `null` after an orderly peer disconnect. */
    suspend fun receive(): ByteString?

    /** Returns after local handoff of the complete message or throws. Reader verification is independent. */
    suspend fun send(message: ByteString)

    /** Idempotently closes this connection and releases its platform resources. */
    suspend fun close(reason: ProximityCloseReason)
}

/** Why a prepared bearer, active connection, or platform host is being released. */
enum class ProximityCloseReason {
    /** The complete proximity presentation finished successfully. */
    COMPLETED,

    /** Engagement succeeded and retrieval continues on a different bearer. */
    HANDOVER_COMPLETED,

    /** Local cancellation or shutdown stopped the attempt. */
    CANCELLED,
    /** Another route won. Close this route without ending the winner. */
    LOST_RACE,
    /** A phase or session deadline elapsed. */
    TIMEOUT,
    /** The reader disconnected or the platform lost the link. Check any outstanding send. */
    PEER_DISCONNECTED,
    /** Invalid protocol input or sequencing stopped processing. */
    PROTOCOL_ERROR,
    /** The host lost a required platform resource or permission. */
    PLATFORM_UNAVAILABLE,
}

/** Local failure classification. Map [code] to reviewed product text. */
sealed interface ProximityError {
    /** Machine-readable reason within the failure category. */
    val code: String
    /** Diagnostic text. Keep sensitive or peer-controlled details out of the UI and logs. */
    val message: String

    /**
     * A required feature, platform service or permission is unavailable.
     *
     * @constructor Identify the unmet prerequisite.
     */
    data class Capability(
        /** Capability failure code. */
        override val code: String,
        /** Prerequisite diagnostic. */
        override val message: String,
    ) : ProximityError
    /**
     * The bearer failed to connect or transfer. Check delivery before retrying.
     *
     * @constructor Identify the failed operation.
     */
    data class Transport(
        /** Transport failure code. */
        override val code: String,
        /** Transport diagnostic. */
        override val message: String,
    ) : ProximityError
    /**
     * A message, sequence or size violates protocol constraints.
     *
     * @constructor Identify the failed protocol check.
     */
    data class Protocol(
        /** Protocol failure code. */
        override val code: String,
        /** Protocol diagnostic. */
        override val message: String,
    ) : ProximityError
    /**
     * Authentication, integrity or a consent binding failed.
     *
     * @constructor Identify the failed security check.
     */
    data class Security(
        /** Security failure code. */
        override val code: String,
        /** Security diagnostic. */
        override val message: String,
    ) : ProximityError
    /**
     * Wallet rules prevent this operation.
     *
     * @constructor Identify the policy decision.
     */
    data class Policy(
        /** Policy refusal code. */
        override val code: String,
        /** Policy diagnostic. */
        override val message: String,
    ) : ProximityError
}

/**
 * Carries a typed failure across a throwing protocol boundary.
 *
 * @constructor Supply the failure and an optional diagnostic cause.
 */
class ProximityException(
    /** Typed cause for recovery decisions. */
    val error: ProximityError,
    cause: Throwable? = null,
) : Exception(error.message, cause)

/** A lost selected connection invalidates application work, including pending consent or signing. */
internal suspend fun <T> whileConnected(
    connection: ProximityConnection,
    peer: String,
    block: suspend () -> T,
): T = supervisorScope {
    val disconnected = async(start = CoroutineStart.UNDISPATCHED) {
        connection.awaitClosed()
        throw ProximityException(
            ProximityError.Transport("peer_disconnected", "The connection to the $peer was lost"),
        )
    }
    // Register closure first so an already closed connection cannot start a new review or signing operation.
    val operation = async(start = CoroutineStart.LAZY) { block() }
    try {
        select {
            disconnected.onAwait { it }
            operation.onAwait { it }
        }
    } finally {
        disconnected.cancel()
        operation.cancel()
    }
}
