@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity

import id.walt.crypto2.algorithms.KeyAgreementAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.MontgomeryCurve
import id.walt.mdoc.objects.engagement.DeviceEngagementCapabilities
import kotlinx.serialization.ExperimentalSerializationApi

/**
 * Versioned interoperability profile boundaries known to the proximity capability registry.
 * Support for a profile does not by itself constitute release qualification or a conformance claim.
 */
enum class MdocProximityProfile(
    /** Stable profile identifier for capability reports. */
    val id: String,
) {
    /** Published 2021 edition with NIST curves and conventional requests. */
    ISO_18013_5_2021("iso-18013-5:2021"),
    /** Pinned edition 2 draft with optional extended requests and whole-request authentication. */
    ISO_18013_5_ED2_DIS_2026("iso-18013-5:ed2-dis-2026"),
    /** August 2026 EUDI ARF 3.0 and FCAF subset. Apply the deployment's trust and signing rules separately. */
    EUDI_ARF_3_FCAF_2026_08("eudi-arf:3.0+fcaf:2026-08"),
}

/** Optional features a holder can advertise in DeviceEngagement. */
enum class MdocProtocolFeature {
    /** Permit a reader signature covering all requested documents. */
    READER_AUTH_ALL,
    /** Permit the edition 2 extended request structures. */
    EXTENDED_REQUESTS,
}

/** Identifies a session key curve. Check [MdocSessionCapabilities.curves] for runtime and profile support. */
enum class MdocSessionCurve(
    /** Key agreement family required by this curve. */
    val agreementAlgorithm: KeyAgreementAlgorithm,
) {
    /** NIST P-256 with ECDH. */
    P256(KeyAgreementAlgorithm.Ecdh),
    /** NIST P-384 with ECDH. */
    P384(KeyAgreementAlgorithm.Ecdh),
    /** NIST P-521 with ECDH. */
    P521(KeyAgreementAlgorithm.Ecdh),
    /** Brainpool P-256, recognized but currently unavailable. */
    BRAINPOOL_P256R1(KeyAgreementAlgorithm.Ecdh),
    /** Brainpool P-320, unavailable and excluded by the EUDI profile. */
    BRAINPOOL_P320R1(KeyAgreementAlgorithm.Ecdh),
    /** Brainpool P-384, recognized but currently unavailable. */
    BRAINPOOL_P384R1(KeyAgreementAlgorithm.Ecdh),
    /** Brainpool P-512, recognized but currently unavailable. */
    BRAINPOOL_P512R1(KeyAgreementAlgorithm.Ecdh),
    /** Curve25519 key agreement where the draft profile and provider permit X25519. */
    X25519(KeyAgreementAlgorithm.Xdh),
    /** Curve448 key agreement where the draft profile and provider permit X448. */
    X448(KeyAgreementAlgorithm.Xdh),
}

/**
 * The four independent dimensions required before a feature or curve can be selected.
 *
 * @constructor Selecting an unavailable feature or curve throws [IllegalArgumentException].
 */
data class MdocCapabilityState(
    /** The engine implements this feature or curve. */
    val implemented: Boolean,
    /** The selected protocol profile permits it. */
    val profilePermitted: Boolean,
    /** The current runtime can provide it. */
    val runtimeAvailable: Boolean,
    /** This session actually uses or advertises it. */
    val sessionSelected: Boolean,
) {
    init {
        require(!sessionSelected || implemented && profilePermitted && runtimeAvailable) {
            "A selected capability must be implemented, profile-permitted, and runtime-available"
        }
    }

    /** True when selection is possible, even if this session did not select it. */
    val available: Boolean get() = implemented && profilePermitted && runtimeAvailable
}

/** Immutable, provider-aware feature and curve decisions for one session. */
class MdocSessionCapabilities private constructor(
    /** Protocol rules used for all decisions in this snapshot. */
    val profile: MdocProximityProfile,
    featureStates: Map<MdocProtocolFeature, MdocCapabilityState>,
    curveStates: Map<MdocSessionCurve, MdocCapabilityState>,
) {
    private val ownedFeatures: Map<MdocProtocolFeature, MdocCapabilityState> = featureStates.toMap()
    /** Optional request features and whether the holder advertises them. */
    val features: Map<MdocProtocolFeature, MdocCapabilityState> get() = ownedFeatures.toMap()
    private val ownedCurves: Map<MdocSessionCurve, MdocCapabilityState> = curveStates.toMap()
    /** Recognized curves, including unavailable alternatives. */
    val curves: Map<MdocSessionCurve, MdocCapabilityState> get() = ownedCurves.toMap()

    /** The single agreement curve chosen by the session key. */
    val selectedCurve: MdocSessionCurve = curves.entries.single { it.value.sessionSelected }.key

    /** Whether the session elected to advertise the given feature. */
    fun selected(feature: MdocProtocolFeature): Boolean = features.getValue(feature).sessionSelected

    internal fun toDeviceEngagementCapabilities(): DeviceEngagementCapabilities? {
        if (features.values.none { it.sessionSelected }) return null
        return DeviceEngagementCapabilities(
            handoverSessionEstablishment = false,
            readerAuthAll = selected(MdocProtocolFeature.READER_AUTH_ALL),
            extendedRequests = selected(MdocProtocolFeature.EXTENDED_REQUESTS),
        )
    }

    /** Checks profile and key restrictions before advertising features for an engagement. */
    companion object {
        private val implementedFeatures = MdocProtocolFeature.entries.toSet()
        private val implementedCurves = setOf(
            MdocSessionCurve.P256,
            MdocSessionCurve.P384,
            MdocSessionCurve.P521,
            MdocSessionCurve.X25519,
            MdocSessionCurve.X448,
        )
        private val nistCurves = setOf(MdocSessionCurve.P256, MdocSessionCurve.P384, MdocSessionCurve.P521)
        private val brainpoolCurves = setOf(
            MdocSessionCurve.BRAINPOOL_P256R1,
            MdocSessionCurve.BRAINPOOL_P320R1,
            MdocSessionCurve.BRAINPOOL_P384R1,
            MdocSessionCurve.BRAINPOOL_P512R1,
        )

        /** Derives the agreement curve from the supplied ephemeral key. Rejects disallowed features and unavailable curves. */
        fun forSession(
            profile: MdocProximityProfile,
            key: Key,
            selectedFeatures: Set<MdocProtocolFeature>,
        ): MdocSessionCapabilities {
            val curve = key.spec.toMdocSessionCurve()
            val permittedFeatures = when (profile) {
                MdocProximityProfile.ISO_18013_5_2021 -> emptySet()
                MdocProximityProfile.ISO_18013_5_ED2_DIS_2026,
                MdocProximityProfile.EUDI_ARF_3_FCAF_2026_08 -> MdocProtocolFeature.entries.toSet()
            }
            val permittedCurves = when (profile) {
                MdocProximityProfile.ISO_18013_5_2021 -> nistCurves
                MdocProximityProfile.ISO_18013_5_ED2_DIS_2026 ->
                    nistCurves + brainpoolCurves + setOf(MdocSessionCurve.X25519, MdocSessionCurve.X448)
                MdocProximityProfile.EUDI_ARF_3_FCAF_2026_08 ->
                    nistCurves + brainpoolCurves - MdocSessionCurve.BRAINPOOL_P320R1
            }
            val featureStates = MdocProtocolFeature.entries.associateWith { feature ->
                MdocCapabilityState(
                    implemented = feature in implementedFeatures,
                    profilePermitted = feature in permittedFeatures,
                    runtimeAvailable = feature in implementedFeatures,
                    sessionSelected = feature in selectedFeatures,
                )
            }
            val curveStates = MdocSessionCurve.entries.associateWith { candidate ->
                val implemented = candidate in implementedCurves
                val runtimeAvailable = candidate == curve && key.capabilities.supportsKeyAgreementAlgorithm(
                    candidate.agreementAlgorithm,
                )
                MdocCapabilityState(
                    implemented = implemented,
                    profilePermitted = candidate in permittedCurves,
                    runtimeAvailable = runtimeAvailable,
                    sessionSelected = candidate == curve,
                )
            }
            return MdocSessionCapabilities(profile, featureStates, curveStates)
        }
    }
}

internal fun KeySpec.toMdocSessionCurve(): MdocSessionCurve = when (this) {
    KeySpec.Ec(EcCurve.P256) -> MdocSessionCurve.P256
    KeySpec.Ec(EcCurve.P384) -> MdocSessionCurve.P384
    KeySpec.Ec(EcCurve.P521) -> MdocSessionCurve.P521
    KeySpec.Ec(EcCurve.BRAINPOOL_P256R1) -> MdocSessionCurve.BRAINPOOL_P256R1
    KeySpec.Ec(EcCurve.BRAINPOOL_P384R1) -> MdocSessionCurve.BRAINPOOL_P384R1
    KeySpec.Ec(EcCurve.BRAINPOOL_P512R1) -> MdocSessionCurve.BRAINPOOL_P512R1
    KeySpec.Montgomery(MontgomeryCurve.X25519) -> MdocSessionCurve.X25519
    KeySpec.Montgomery(MontgomeryCurve.X448) -> MdocSessionCurve.X448
    else -> throw IllegalArgumentException("Unsupported mdoc session key specification: $this")
}
