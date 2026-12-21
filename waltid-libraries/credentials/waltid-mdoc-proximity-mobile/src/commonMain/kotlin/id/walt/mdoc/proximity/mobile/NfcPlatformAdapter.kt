package id.walt.mdoc.proximity.mobile

import id.walt.mdoc.proximity.ProximityCloseReason
import kotlinx.coroutines.CoroutineScope

/** Side-effect-free host-card-emulation availability. */
public sealed interface NfcHostAvailability {
    /** Every prerequisite for starting an NFC host session is currently satisfied. */
    public data object Available : NfcHostAvailability

    /**
     * NFC hosting cannot currently start.
     *
     * @constructor Use nonblank fields and omit sensitive diagnostics.
     */
    public data class Unavailable(
        /** Machine-readable failure reason for host remediation. */
        public val code: String,
        /** Safe explanation of the missing prerequisite. */
        public val message: String,
    ) : NfcHostAvailability {
        init {
            require(code.isNotBlank() && message.isNotBlank())
        }
    }
}

/** Session-scoped platform host for APDU delivery and field-deactivation callbacks. */
public interface PreparedNfcHostSession {
    /**
     * Idempotently disables routing and releases every platform resource. Successful close drains
     * pending APDU responses with a finite deadline; cancellation and field loss release immediately.
     * Passing bytes to the platform does not establish that the reader received or verified them.
     */
    public suspend fun close(reason: ProximityCloseReason)
}

/** Result of arming one platform NFC host session after a successful capability check. */
public sealed interface NfcHostPreparation {
    /**
     * The platform routing and lifecycle resources are armed for exactly this session.
     *
     * @constructor Return ownership of the armed session to the caller.
     */
    public data class Ready(
        /** Close this session to release platform routing. */
        public val session: PreparedNfcHostSession,
    ) : NfcHostPreparation

    /**
     * A runtime prerequisite changed or session-scoped platform setup could not be acquired.
     *
     * @constructor Return the reason preparation failed after releasing any partial resources.
     */
    public data class Unavailable(
        /** Prerequisite or setup failure that prevented arming. */
        public val availability: NfcHostAvailability.Unavailable,
    ) : NfcHostPreparation
}

/** Narrow Android HCE / Apple CardSession boundary. */
public interface NfcHostPlatformAdapter {
    /**
     * Whether active platform UI currently prevents an interactive holder decision. This follows
     * actual presentment and dismissal, independently of the selected or observed data bearer.
     * Hosts without modal NFC UI leave it false. Reads must be safe from the session dispatcher.
     */
    public val isUserInteractionBlocked: Boolean get() = false

    /** Checks hardware, OS, service routing, and runtime prerequisites without arming a session. */
    public suspend fun capability(): NfcHostAvailability

    /**
     * Arms exactly one generation-bound router.
     *
     * Known prerequisite races and session-scoped acquisition failures are returned as a typed
     * [NfcHostPreparation.Unavailable]. Unexpected implementation failures may still throw.
     */
    public suspend fun prepare(
        router: NfcHostApduRouter,
        sessionScope: CoroutineScope,
    ): NfcHostPreparation
}
