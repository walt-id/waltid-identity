package id.walt.openid4vci.attestation

import id.walt.openid4vci.clientauth.attestation.VerifiedClientAttestation
import id.walt.openid4vci.deferred.AcceptedKeyAttestation
import id.walt.openid4vci.proofs.VerifiedAttestationProof
import id.walt.openid4vci.proofs.VerifiedCredentialProof
import id.walt.openid4vci.proofs.VerifiedJwtProof
import id.walt.openid4vci.proofs.attestation.toAccepted
import id.walt.openid4vci.requests.credential.AcceptedCredentialRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

/**
 * The wallet attestations a credential request was accepted with: the client attestation bound to the access
 * token and the key attestations of its proofs, each once. Verified evidence only, never a rejected attestation.
 *
 * It still holds keys and status-list signer material. Callers that report it downstream select what they pass on.
 */
@Serializable
data class CredentialAttestationEvidence(
    val clientAttestation: VerifiedClientAttestation? = null,
    val keyAttestations: List<AcceptedKeyAttestation> = emptyList(),
) {
    companion object {
        /**
         * Null when the request carried no attestation. Proofs that repeat one key attestation are verified one by
         * one, so their copies can differ in [VerifiedAttestationStatus.capturedAt] only; that does not make them
         * distinct.
         */
        fun of(
            clientAttestation: VerifiedClientAttestation?,
            keyAttestations: List<AcceptedKeyAttestation>,
        ): CredentialAttestationEvidence? {
            val distinct = keyAttestations.distinctBy { it.copy(status = it.status?.copy(capturedAt = 0)) }
            return if (clientAttestation == null && distinct.isEmpty()) null
            else CredentialAttestationEvidence(clientAttestation, distinct)
        }
    }
}

/** Evidence of a transaction accepted for deferred delivery. */
fun AcceptedCredentialRequest.attestationEvidence(): CredentialAttestationEvidence? =
    CredentialAttestationEvidence.of(clientAttestation, proofs.orEmpty().mapNotNull { it.keyAttestation })

/**
 * Evidence of an immediate issuance, built after signing, so it never fails an issued response.
 * [KeyAttestationVerifier] always records the lifetime; an attestation from another proof verifier without one,
 * or one that cannot be reduced to evidence, is left out of the report.
 */
internal suspend fun attestationEvidence(
    clientAttestation: VerifiedClientAttestation?,
    proofs: List<VerifiedCredentialProof>,
): CredentialAttestationEvidence? = CredentialAttestationEvidence.of(
    clientAttestation,
    proofs.mapNotNull { proof ->
        val attestation = when (proof) {
            is VerifiedJwtProof -> proof.keyAttestation
            is VerifiedAttestationProof -> proof.attestation
            else -> null
        }?.takeIf { it.lifetime != null } ?: return@mapNotNull null
        try {
            attestation.toAccepted()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "Key attestation left out of the issued credential's attestation report" }
            null
        }
    },
)

private val log = KotlinLogging.logger { }
