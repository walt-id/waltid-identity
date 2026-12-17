package id.walt.openid4vci.proofs.attestation

import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.exportPublicJwk
import id.walt.openid4vci.attestation.AttestationTrustMatch
import id.walt.openid4vci.attestation.VerifiedAttestationLifetime
import id.walt.openid4vci.attestation.VerifiedAttestationStatus
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

/**
 * Verified key attestation evidence kept after acceptance: persisted for deferred delivery and reported with the
 * credential response. The assurance fields are null when the attestation omits them or the transaction was accepted
 * before they were captured.
 */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class AcceptedKeyAttestation(
    val lifetime: VerifiedAttestationLifetime,
    val attestedKeyThumbprints: Set<String>,
    val status: VerifiedAttestationStatus? = null,
    val keyStorage: List<String>? = null,
    val userAuthentication: List<String>? = null,
    val certification: String? = null,
    /** The registry entry that admitted the attester; null when a configured key or anchor did. */
    val trust: AttestationTrustMatch? = null,
)

/**
 * The evidence kept after acceptance. Throws when [VerifiedKeyAttestation.lifetime] is missing, which only a proof
 * verifier other than [KeyAttestationVerifier] can leave out.
 */
internal suspend fun VerifiedKeyAttestation.toAccepted(): AcceptedKeyAttestation = AcceptedKeyAttestation(
    lifetime = requireNotNull(lifetime) { "Verified key attestation is missing lifetime evidence" },
    attestedKeyThumbprints = attestedKeys.map { key -> Jwk.sha256Thumbprint(key.exportPublicJwk()) }.toSet(),
    status = status,
    keyStorage = keyStorage,
    userAuthentication = userAuthentication,
    certification = certification,
    trust = trust,
)
