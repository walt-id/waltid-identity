package id.walt.openid4vci.responses.credential

import id.walt.openid4vci.clientauth.attestation.VerifiedClientAttestation
import id.walt.openid4vci.proofs.attestation.AcceptedKeyAttestation
import id.walt.openid4vci.proofs.attestation.toAccepted
import id.walt.openid4vci.proofs.VerifiedAttestationProof
import id.walt.openid4vci.proofs.VerifiedCredentialProof
import id.walt.openid4vci.proofs.VerifiedJwtProof
import id.walt.openid4vci.requests.credential.AcceptedCredentialRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException

/**
 * The wallet attestations a credential request was accepted with: the client attestation bound to the access
 * token and the key attestations of its proofs, each once. Verified evidence only, never a rejected attestation.
 *
 * It still holds keys and status-list signer material. Callers that report it downstream select what they pass on.
 */
data class CredentialAttestationEvidence(
    val clientAttestation: VerifiedClientAttestation? = null,
    val keyAttestations: List<AcceptedKeyAttestation> = emptyList(),
) {
    companion object {
        /** Null when the request carried no attestation. Repeated proofs of the same key attestation produce one entry, even if observed at different times. */
        fun of(
            clientAttestation: VerifiedClientAttestation?,
            keyAttestations: List<AcceptedKeyAttestation>,
        ): CredentialAttestationEvidence? {
            val distinct = keyAttestations.distinctBy { it.sameAttestation() }
            return if (clientAttestation == null && distinct.isEmpty()) null
            else CredentialAttestationEvidence(clientAttestation, distinct)
        }

        /**
         * Proofs that repeat one key attestation verify it once each, so their copies differ only in when the status
         * was captured. Everything else identifies the attestation.
         */
        private fun AcceptedKeyAttestation.sameAttestation(): AcceptedKeyAttestation =
            copy(status = status?.copy(capturedAt = 0))
    }
}

/** Evidence of a transaction accepted for deferred delivery. */
fun AcceptedCredentialRequest.attestationEvidence(): CredentialAttestationEvidence? =
    CredentialAttestationEvidence.of(clientAttestation, proofs.orEmpty().mapNotNull { it.keyAttestation })

/**
 * Evidence of an immediate issuance, built after signing, so it never fails an issued response. A key attestation
 * that cannot be reduced to evidence, such as one from another proof verifier without a lifetime, is left out of
 * the report with a warning.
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
        } ?: return@mapNotNull null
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
