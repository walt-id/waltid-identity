package id.walt.wallet2.mobile.proximity

/** Versioned mdoc interoperability boundary selected for one proximity session. */
public enum class ProximityProfile(
    /** Stable identifier suitable for configuration and diagnostics. */
    public val id: String,
) {
    /** ISO/IEC 18013-5:2021 compatibility boundary. */
    Iso1801352021("iso-18013-5:2021"),

    /** ISO/IEC 18013-5 edition-2 DIS implementation boundary. */
    Iso180135Edition2Dis2026("iso-18013-5:ed2-dis-2026"),

    /** EUDI ARF 3.0 plus the pinned August 2026 FCAF restrictions. */
    EudiArf3Fcaf202608("eudi-arf:3.0+fcaf:2026-08"),
}

/** BLE roles a holder may prepare for one in-person presentation. */
public enum class ProximityBleRoles {
    /** The holder scans for the reader and connects as a GATT client. */
    CentralClient,
    /** The holder advertises and accepts a connection as a GATT server. */
    PeripheralServer,
    /** Prepare both BLE roles so either connection direction can be used. */
    Dual,
}

/** Bearer selection policy kept separate from the app-visible session state. */
public enum class ProximityBleBearerPolicy {
    /** Transfer messages using GATT even when L2CAP is available. */
    GattOnly,
    /** Prefer an L2CAP channel where supported and allow GATT otherwise. */
    PreferL2cap,
}

/**
 * Complete BLE bearer configuration; it cannot exist unless BLE retrieval is selected.
 *
 * @constructor Defaults to both holder roles and prefers L2CAP where available. Choose GATT only when required
 * by the peer or profile.
 */
public data class ProximityBleConfiguration(
    /** Holder GATT roles prepared for the session. */
    public val roles: ProximityBleRoles = ProximityBleRoles.Dual,
    /** GATT/L2CAP selection policy applied within the selected roles. */
    public val bearerPolicy: ProximityBleBearerPolicy =
        ProximityBleBearerPolicy.PreferL2cap,
)

/**
 * Complete conventional NFC retrieval length contract.
 *
 * @constructor Set command limits from 255 to 65,535 bytes and response limits from 256 to 65,536 bytes. Both
 * default to their maxima.
 */
public data class ProximityNfcRetrievalConfiguration(
    /** Maximum command-data bytes accepted by the holder. */
    public val maximumCommandDataLength: Int = 65535,
    /** Maximum response-data bytes returned by the holder. */
    public val maximumResponseDataLength: Int = 65536,
) {
    init {
        require(maximumCommandDataLength in 255..65_535)
        require(maximumResponseDataLength in 256..65_536)
    }
}

/**
 * Nonempty conventional retrieval plan used by QR or NFC handover.
 *
 * @constructor Select at least one bearer. BLE is the sole default. Set [bluetoothLowEnergy] to null to omit it.
 */
public data class ProximityRetrievalOptions(
    /** Optional BLE role and bearer policy. */
    public val bluetoothLowEnergy: ProximityBleConfiguration? = ProximityBleConfiguration(),
    /** Optional conventional NFC command/response contract. */
    public val nfc: ProximityNfcRetrievalConfiguration? = null,
    /** Whether to offer Wi-Fi Aware with mandatory NCS-SK-128 security. */
    public val wifiAware: Boolean = false,
) {
    init { require(bluetoothLowEnergy != null || nfc != null || wifiAware) { "A retrieval plan must contain a bearer" } }
}

/** Conventional NFC Forum handover selection; provisional NFCv2 has its own session variant. */
public enum class ProximityNfcHandover {
    /** Holder-selected retrieval methods. */
    Static,
    /** Reader-selected retrieval method. */
    Negotiated,
}

/** Owns engagement and compatible retrieval together for one single-use session. */
public sealed interface ProximitySessionConfiguration {
    /**
     * QR engagement with a nonempty conventional retrieval plan.
     *
     * @constructor Advertise the selected retrieval methods through QR. The default offers BLE only.
     */
    public data class Qr(
        /** Bearers advertised by the QR engagement. */
        public val retrieval: ProximityRetrievalOptions =
            ProximityRetrievalOptions(),
    ) : ProximitySessionConfiguration

    /**
     * Conventional NFC handover with an optional, separately selected QR fallback.
     *
     * @constructor Select handover and retrieval together. Optional QR fallback must use identical policies and
     * size limits for shared bearers.
     */
    public data class ConventionalNfc(
        /** NFC Forum handover mode. */
        public val handover: ProximityNfcHandover,
        /** Bearers offered through NFC handover. */
        public val retrieval: ProximityRetrievalOptions,
        /** Nonempty QR plan. Shared bearers use the same BLE policy and conventional NFC length limits. */
        public val qrFallback: ProximityRetrievalOptions? = null,
    ) : ProximitySessionConfiguration {
        init {
            requireSharedBlePolicy(retrieval.bluetoothLowEnergy, qrFallback?.bluetoothLowEnergy)
            require(retrieval.nfc == null || qrFallback?.nfc == null || retrieval.nfc == qrFallback.nfc) {
                "QR and NFC handover must use the same conventional NFC retrieval length limits"
            }
        }
    }

    /**
     * Provisional NFCv2 engagement and its mandatory same-channel retrieval.
     *
     * @constructor Set a command limit from 1 to 65,536 bytes. Optional QR fallback must match any shared BLE
     * policy. This mode requires a profile supporting NFCv2.
     */
    public data class ProvisionalNfcV2(
        /** Maximum command data in bytes, from 1 to 65,536 inclusive. */
        public val maximumCommandDataLength: Int = 65536,
        /** Optional NFCv2 hybrid BLE bearer. */
        public val bluetoothLowEnergy: ProximityBleConfiguration? = null,
        /** Nonempty conventional plan advertised by QR, when selected. */
        public val qrFallback: ProximityRetrievalOptions? = null,
        /** Whether to offer a hybrid Wi-Fi Aware bearer with mandatory NCS-SK-128 security. */
        public val wifiAware: Boolean = false,
    ) : ProximitySessionConfiguration {
        init {
            require(maximumCommandDataLength in 1..65_536)
            requireSharedBlePolicy(bluetoothLowEnergy, qrFallback?.bluetoothLowEnergy)
        }
    }
}

/** Holder authentication frozen for a reviewed document response. */
public enum class ProximityDeviceAuthenticationMethod {
    /** Sign the device authentication data with the holder key. */
    Signature,
    /** Authenticate the response with a message authentication code derived using key agreement. */
    Mac,
}

/** Explicit allowlist and preference applied before an immutable review is constructed. */
public enum class ProximityDeviceAuthenticationPolicy(
    internal val preferenceOrder: List<ProximityDeviceAuthenticationMethod>,
) {
    /** Require device signature; credentials whose keys cannot sign are unavailable. */
    SignatureOnly(listOf(ProximityDeviceAuthenticationMethod.Signature)),

    /** Require device MAC; credentials whose keys cannot agree a MAC key are unavailable. */
    MacOnly(listOf(ProximityDeviceAuthenticationMethod.Mac)),

    /** Prefer signature and fall back to MAC only before constructing the immutable review. */
    PreferSignature(
        listOf(
            ProximityDeviceAuthenticationMethod.Signature,
            ProximityDeviceAuthenticationMethod.Mac,
        ),
    ),

    /** Prefer MAC and fall back to signature only before constructing the immutable review. */
    PreferMac(
        listOf(
            ProximityDeviceAuthenticationMethod.Mac,
            ProximityDeviceAuthenticationMethod.Signature,
        ),
    ),
}

/**
 * Minimum coverage before interactive review. Malformed or invalid signatures and verified
 * reader-path revocation always block disclosure. Configure required status checks separately.
 */
public enum class ProximityReaderPolicy {
    /** Anonymous or cryptographically valid but untrusted readers may reach explicit holder consent. */
    AllowAnonymousOrUntrusted,

    /** Require a trusted whole-request signature or trusted signature coverage for every reviewed document. */
    RequireTrusted,
}

/**
 * Immutable configuration for one single-use proximity session.
 *
 * @constructor Defaults to QR, BLE, signatures and review on each request. The EUDI profile requires a trusted
 * reader and signatures. The message limit must be between one byte and 16 MiB.
 */
public data class ProximityConfiguration(
    /** Protocol and application-profile boundary to enforce. */
    public val profile: ProximityProfile =
        ProximityProfile.Iso180135Edition2Dis2026,
    /** Engagement and compatible retrieval plans owned by this session. */
    public val session: ProximitySessionConfiguration = ProximitySessionConfiguration.Qr(),
    /**
     * Minimum reader trust before review. The EUDI profile requires a trusted reader. Other profiles permit
     * anonymous or untrusted readers by default.
     */
    public val readerPolicy: ProximityReaderPolicy = profile.defaultReaderPolicy(),
    /** Allowed and preferred holder-authentication methods. */
    public val deviceAuthenticationPolicy: ProximityDeviceAuthenticationPolicy =
        ProximityDeviceAuthenticationPolicy.SignatureOnly,
    /** Host trust policy for verified reader evidence. The default grants no reader trust. */
    public val readerTrustEvaluator: ProximityReaderTrustEvaluator =
        UnconfiguredProximityReaderTrustEvaluator,
    /**
     * Host policy for credential eligibility. The default relies on local MSO validity and makes no revocation
     * lookup.
     */
    public val credentialStatusEvaluator: ProximityCredentialStatusEvaluator =
        UnconfiguredProximityCredentialStatusEvaluator,
    /** Ordered application-profile registry for request extensions. */
    public val applicationProfiles: ProximityApplicationProfileRegistry =
        ProximityApplicationProfileRegistry.Empty,
    /** Bearer limit in bytes, from 1 byte through 16 MiB (default 1 MiB). Independent request,
     * response, session envelope and reader limits also apply. */
    public val maximumMessageBytes: Int = 1048576,
    /** Explicit holder-approval behavior, independent of engagement and retrieval methods. */
    public val approval: ProximityApproval = ProximityApproval.AskEachTime,
) {
    /** Derives a configuration for [profile], preserving a stronger reader policy already selected by the host. */
    public fun withProfile(profile: ProximityProfile): ProximityConfiguration =
        copy(profile = profile, readerPolicy = if (profile == ProximityProfile.EudiArf3Fcaf202608) ProximityReaderPolicy.RequireTrusted else readerPolicy)

    init {
        require(maximumMessageBytes in 1..16_777_216) {
            "Maximum proximity message size must be between 1 byte and 16 MiB"
        }
        require(
            profile != ProximityProfile.EudiArf3Fcaf202608 ||
                readerPolicy == ProximityReaderPolicy.RequireTrusted
        ) { "The selected EUDI profile requires an authenticated and trusted reader" }
        require(
            profile != ProximityProfile.EudiArf3Fcaf202608 ||
                deviceAuthenticationPolicy == ProximityDeviceAuthenticationPolicy.SignatureOnly
        ) { "The selected EUDI profile requires device-signature authentication" }
        require(profile != ProximityProfile.Iso1801352021 || session !is ProximitySessionConfiguration.ProvisionalNfcV2) {
            "NFC Engagement v2 is not part of the ISO/IEC 18013-5:2021 compatibility profile"
        }

    }
}

private fun ProximityProfile.defaultReaderPolicy() = when (this) {
    ProximityProfile.EudiArf3Fcaf202608 -> ProximityReaderPolicy.RequireTrusted
    ProximityProfile.Iso1801352021, ProximityProfile.Iso180135Edition2Dis2026 -> ProximityReaderPolicy.AllowAnonymousOrUntrusted
}
