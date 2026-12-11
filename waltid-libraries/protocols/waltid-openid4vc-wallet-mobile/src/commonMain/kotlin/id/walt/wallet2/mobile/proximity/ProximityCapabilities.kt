package id.walt.wallet2.mobile.proximity

/**
 * Stable, non-sensitive failure exposed by the Wallet SDK.
 *
 * @constructor Supply a nonblank code and display-safe message. Choose recovery according to whether this
 * session can continue.
 */
public data class ProximityError(
    /** Layer-stable failure category. */
    public val category: ProximityErrorCategory,
    /** Stable machine-readable error code. */
    public val code: String,
    /** Display-safe diagnostic message. */
    public val message: String,
    /** Whether recovery uses the prerequisite loop or requires a new session. */
    public val recovery: ProximityRecovery,
) {
    /** Host actions for this safe error code; terminal failures require a fresh session afterward. */
    public val remediationActions: List<ProximityRemediationAction>
        get() = code.toRemediationActions()

    init {
        require(code.isNotBlank()) { "A proximity error code must not be blank" }
        require(message.isNotBlank()) { "A proximity error message must not be blank" }
    }
}

/** Recovery action supported by the phase that reported a failure. */
public enum class ProximityRecovery {
    /** No retry is suggested for this result. */
    None,
    /** Remediate and recheck prerequisites in this still-active session. */
    RetryPrerequisites,
    /** This session is terminal; create a fresh session to try again. */
    StartNewSession,
}

/** Layer-stable error category; raw dependency and platform exceptions are never exposed. */
public enum class ProximityErrorCategory {
    /** A device, permission or runtime prerequisite is missing. Inspect the suggested remediation actions. */
    Capability,
    /** The wallet could not prepare or complete the initial QR or NFC handover. */
    Engagement,
    /** A retrieval channel failed during setup, transfer or teardown. */
    Transport,
    /** The exchange violated the expected message format or session sequence. */
    Protocol,
    /** A reader authentication statement could not be parsed or verified. */
    ReaderAuthentication,
    /** Reader evidence failed the configured trust requirements. */
    Trust,
    /** A required credential was unavailable or failed an eligibility check. */
    Credential,
    /** The wallet could not use the holder key for the requested device authentication. */
    HolderKey,
    /** An application profile could not handle the request or its authorization data. */
    ApplicationProfile,
    /** The submitted choice no longer matches the review. Use the current session state before asking again. */
    StaleSubmission,
    /** The operation conflicts with the selected profile or wallet policy. */
    Policy,
    /** An internal failure interrupted the operation. Follow the error's recovery guidance. */
    Internal,
}

/** Normalized host remediation suggested by a side-effect-free prerequisite check. */
public enum class ProximityRemediationAction {
    /** Ask the user for the platform Bluetooth permissions needed by this route. */
    RequestBluetoothPermission,
    /** Ask for permission to discover or connect to nearby Wi-Fi devices. */
    RequestNearbyWifiPermission,
    /** Ask for local network access before retrying this route. */
    RequestLocalNetworkPermission,
    /** Direct the user to the app's system settings to restore access. */
    OpenApplicationSettings,
    /** Ask the user to turn on Bluetooth before rechecking availability. */
    EnableBluetooth,
    /** Ask the user to turn on Wi-Fi before rechecking availability. */
    EnableWifi,
    /** Ask the user to turn on NFC before rechecking availability. */
    EnableNfc,
    /** This device cannot provide the required capability. Use a compatible device. */
    UseSupportedDevice,
    /** Recheck prerequisites when the transient condition clears. */
    Retry,
}

/**
 * One transport's independent support dimensions.
 *
 * @constructor Report build support, profile permission, runtime observation and selection independently. All
 * four must allow startup.
 */
public data class ProximityTransportCapability(
    /** Whether this SDK build implements the method. */
    public val implemented: Boolean,
    /** Whether the selected profile permits the method. */
    public val profilePermitted: Boolean,
    /** Independent runtime observation; an unselected route need not have been probed. */
    public val runtime: ProximityRuntimeObservation,
    /** Whether the session configuration selected the method. */
    public val selected: Boolean,
) {
    /** Whether a session may prepare this selected transport now. */
    public val mayStart: Boolean
        get() = implemented && profilePermitted && runtime is ProximityRuntimeObservation.Available && selected

    /** Whether runtime availability was positively observed. */
    public val runtimeAvailable: Boolean get() = runtime is ProximityRuntimeObservation.Available
    /** Observed runtime failure, if a check was performed and failed. */
    public val unavailable: ProximityError?
        get() = (runtime as? ProximityRuntimeObservation.Unavailable)?.error
    /** Host actions from the runtime observation. */
    public val remediationActions: List<ProximityRemediationAction>
        get() = (runtime as? ProximityRuntimeObservation.Unavailable)?.remediationActions.orEmpty()
}

/** Runtime evidence is independent of whether the host selected a method. */
public sealed interface ProximityRuntimeObservation {
    /** No runtime probe has been performed for this method. */
    public data object NotChecked : ProximityRuntimeObservation
    /** The runtime probe succeeded. */
    public data object Available : ProximityRuntimeObservation
    /**
     * The runtime probe failed with an explicit host recovery path.
     *
     * @constructor Pair the observed error with distinct host actions. Leave the list empty if the host has no
     * remedy.
     */
    public data class Unavailable(
        /** Observed failure with its recovery semantics. */
        public val error: ProximityError,
        /** Available host actions for this observation. */
        public val remediationActions: List<ProximityRemediationAction> = emptyList(),
    ) : ProximityRuntimeObservation {
        init { require(remediationActions.distinct().size == remediationActions.size) }
    }
}

/**
 * Side-effect-free prerequisite snapshot. No radio resource or session material has been created.
 *
 * @constructor Report each selected engagement and bearer consistently with the session plan. A positive
 * observation reserves no device resources.
 */
public data class ProximityCapabilities(
    /** Profile against which the capabilities were evaluated. */
    public val profile: ProximityProfile,
    /** Selected plans used to relate independent transport observations to viable routes. */
    public val session: ProximitySessionConfiguration,
    /** QR engagement capability. */
    public val qrEngagement: ProximityTransportCapability,
    /** NFC engagement capability. */
    public val nfcEngagement: ProximityTransportCapability,
    /** BLE device-retrieval capability. */
    public val bluetoothLowEnergy: ProximityTransportCapability,
    /** Conventional NFC device-retrieval capability. */
    public val nfcRetrieval: ProximityTransportCapability,
    /** Provisional NFCv2 same-channel device-retrieval capability. */
    public val nfcV2Retrieval: ProximityTransportCapability,
    /** Wi-Fi Aware device-retrieval capability. */
    public val wifiAwareRetrieval: ProximityTransportCapability,
) {
    init {
        require(
            qrEngagement.selected == (session.qrRetrieval != null) &&
                nfcEngagement.selected == (session !is ProximitySessionConfiguration.Qr) &&
                bluetoothLowEnergy.selected == (session.bleConfiguration != null) &&
                nfcRetrieval.selected == (session.nfcRetrieval?.nfc != null || session.qrRetrieval?.nfc != null) &&
                nfcV2Retrieval.selected == (session is ProximitySessionConfiguration.ProvisionalNfcV2) &&
                wifiAwareRetrieval.selected == session.wifiAwareSelected
        ) { "Capability selection must match the owning session retrieval plans" }
        require(!nfcV2Retrieval.mayStart || nfcEngagement.mayStart) {
            "NFCv2 same-channel retrieval cannot start without NFC engagement"
        }
    }

    /** Whether the selected QR plan has an available engagement and retrieval bearer. */
    public val qrMayStart: Boolean get() = qrEngagement.mayStart && planReady(session.qrRetrieval) { it.mayStart }

    /** Whether the selected NFC plan has an available engagement and retrieval bearer. */
    public val nfcMayStart: Boolean get() = nfcReady { it.mayStart }

    /** Whether at least one complete selected route can start. */
    public val mayStart: Boolean get() = qrMayStart || nfcMayStart

    /** Distinct host remediations for selected unavailable methods. */
    public val remediationActions: List<ProximityRemediationAction>
        get() = listOf(
            qrEngagement,
            nfcEngagement,
            bluetoothLowEnergy,
            nfcRetrieval,
            nfcV2Retrieval,
            wifiAwareRetrieval,
        ).filter { it.selected }.flatMap { it.remediationActions }.distinct()

    // Waiting for permission only makes sense if fixing it can complete at least one route.
    internal val permanentFailure: ProximityError?
        get() {
            fun possible(method: ProximityTransportCapability): Boolean =
                method.mayStart || method.unavailable?.recovery == ProximityRecovery.RetryPrerequisites
            if (possible(qrEngagement) && planReady(session.qrRetrieval, ::possible) || nfcReady(::possible)) return null
            return listOf(nfcEngagement, bluetoothLowEnergy, nfcRetrieval, nfcV2Retrieval, wifiAwareRetrieval)
                .first { it.selected && !possible(it) }.unavailable
        }

    private fun nfcReady(usable: (ProximityTransportCapability) -> Boolean): Boolean = usable(nfcEngagement) && when (session) {
        is ProximitySessionConfiguration.Qr -> false
        is ProximitySessionConfiguration.ConventionalNfc -> planReady(session.retrieval, usable)
        is ProximitySessionConfiguration.ProvisionalNfcV2 -> usable(nfcV2Retrieval)
    }

    private fun planReady(plan: ProximityRetrievalOptions?, usable: (ProximityTransportCapability) -> Boolean): Boolean =
        plan != null && (
            (plan.bluetoothLowEnergy != null && usable(bluetoothLowEnergy)) ||
                (plan.nfc != null && usable(nfcRetrieval)) ||
                (plan.wifiAware && usable(wifiAwareRetrieval))
            )
}
