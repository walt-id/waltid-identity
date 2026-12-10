package id.walt.openid4vci.attestation

import id.walt.trust.model.AuthenticityState
import id.walt.trust.model.SourceFamily
import id.walt.trust.model.TrustDecision
import id.walt.trust.model.TrustDecisionCode
import id.walt.trust.model.TrustedEntityType
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

/**
 * The trust-registry entry that admitted an attestation signer: which trust list ([sourceId]) and which listed
 * entity and service. Public trust-list data only, no certificates or keys.
 *
 * Absent when a configured key or trust anchor admitted the signer without a registry.
 */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class AttestationTrustMatch(
    val decision: TrustDecisionCode,
    val sourceId: String? = null,
    val sourceFamily: SourceFamily? = null,
    val sourceAuthenticity: AuthenticityState? = null,
    val entityId: String? = null,
    val entityName: String? = null,
    val entityType: TrustedEntityType? = null,
    val serviceId: String? = null,
) {
    companion object {
        /** Call only with a decision the caller accepted. */
        fun from(decision: TrustDecision): AttestationTrustMatch = AttestationTrustMatch(
            decision = decision.decision,
            sourceId = decision.matchedSource?.sourceId ?: decision.matchedEntity?.sourceId,
            sourceFamily = decision.matchedSource?.sourceFamily,
            sourceAuthenticity = decision.sourceAssurance.authenticityState,
            entityId = decision.matchedEntity?.entityId,
            entityName = decision.matchedEntity?.legalName,
            entityType = decision.matchedEntity?.entityType,
            serviceId = decision.matchedService?.serviceId,
        )
    }
}
