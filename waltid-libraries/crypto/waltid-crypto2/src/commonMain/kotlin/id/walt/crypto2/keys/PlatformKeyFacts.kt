package id.walt.crypto2.keys

import id.walt.crypto2.serialization.BinaryData
import kotlinx.serialization.Serializable

/** Origin of private key material; hardware storage does not imply hardware generation. */
@Serializable
public enum class KeyOrigin {
    /** The provider generated the private material. */
    GENERATED,
    /** The provider imported existing material. Other copies can exist. */
    IMPORTED,
    /** The origin could not be established. */
    UNKNOWN,
}

/** Observed native security level, not a certification or issuer assurance rating. */
@Serializable
public enum class KeySecurityLevel {
    /** Software implementation with no reported hardware isolation. */
    SOFTWARE,
    /** The provider reports execution in a trusted execution environment. */
    TRUSTED_ENVIRONMENT,
    /** The provider reports Android StrongBox protection. */
    STRONGBOX,
    /** The provider reports Apple Secure Enclave protection. */
    SECURE_ENCLAVE,
    /** The execution tier could not be established. */
    UNKNOWN,
}

/** Observed protection of the native key. */
@Serializable
public enum class KeyProtectionLevel {
    /** The provider reports hardware protection. Check the security level for the specific tier. */
    HARDWARE,
    /** The provider reports software protection. */
    SOFTWARE,
    /** Protection could not be established. */
    UNKNOWN,
}

/**
 * Evidence returned by a provider. Applications must verify it before making assurance claims.
 *
 * @constructor Keep the original statement, format and accompanying certificates together.
 */
@Serializable
public data class KeyAttestation(
    /** Nonblank provider identifier for the statement format. Use it to choose a verifier. */
    public val format: String,
    /** Nonempty raw evidence. Verify its binding to the key and expected challenge where applicable. */
    public val statement: BinaryData,
    /**
     * Certificates supplied with the statement, in provider order. Empty when absent. Select trust anchors
     * independently.
     */
    public val certificateChain: List<BinaryData> = emptyList(),
) {
    init {
        require(format.isNotBlank()) { "Attestation format cannot be blank" }
        require(statement.size > 0) { "Attestation statement cannot be empty" }
    }
}

/** Source used to validate the key's authorization policy; none of these values is attestation. */
@Serializable
public enum class KeyAuthorizationEvidence {
    /** The provider has not established the authorization policy. */
    UNKNOWN,
    /** Authorization settings were read from the native key's attributes. */
    NATIVE_ATTRIBUTES,
    /** Authorization settings come from an SDK creation record bound to the native entry. */
    CREATION_RECORD,
}

/**
 * Observed native facts. Unknown values are not evidence of hardware or certification.
 *
 * @constructor Record only facts established for this key. Omitted facts default to unknown or absent.
 */
@kotlinx.serialization.Serializable
public data class PlatformKeyFacts(
    /** Native generation/import origin, or unknown when unavailable. */
    public val origin: id.walt.crypto2.keys.KeyOrigin = id.walt.crypto2.keys.KeyOrigin.UNKNOWN,
    /** Observed execution tier, independent of key origin. */
    public val securityLevel: id.walt.crypto2.keys.KeySecurityLevel = id.walt.crypto2.keys.KeySecurityLevel.UNKNOWN,
    /** Native key protection classification. */
    public val protection: id.walt.crypto2.keys.KeyProtectionLevel = id.walt.crypto2.keys.KeyProtectionLevel.UNKNOWN,
    /** Native evidence, not a verified key-attestation JWT or certification result. */
    public val attestation: id.walt.crypto2.keys.KeyAttestation? = null,
    /** How the authorization policy was established; iOS ACL flags cannot be independently read back. */
    public val authorizationEvidence: id.walt.crypto2.keys.KeyAuthorizationEvidence = id.walt.crypto2.keys.KeyAuthorizationEvidence.UNKNOWN,
)
