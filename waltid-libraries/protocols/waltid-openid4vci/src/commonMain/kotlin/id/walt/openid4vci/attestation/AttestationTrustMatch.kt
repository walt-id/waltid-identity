package id.walt.openid4vci.attestation

import id.walt.trust.model.SourceFamily
import id.walt.trust.model.TrustDecision
import id.walt.trust.model.TrustEvidence
import id.walt.trust.model.TrustedEntityType
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

/**
 * The trust-registry entry that admitted an attestation signer: which trust list ([sourceId]) and which listed
 * entity and service. Public trust-list data only, no certificates or keys.
 *
 * Absent when a configured key or trust anchor admitted the signer without a registry.
 *
 * It travels in access tokens and persisted deferred transactions, so the codes are kept as the names of their
 * trust-model enums ([id.walt.trust.model.TrustDecisionCode], [id.walt.trust.model.SourceFamily],
 * [id.walt.trust.model.AuthenticityState], [id.walt.trust.model.TrustedEntityType]): a value added later still decodes.
 */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class AttestationTrustMatch(
    val decision: String,
    val sourceId: String? = null,
    val sourceFamily: String? = null,
    val sourceAuthenticity: String? = null,
    val entityId: String? = null,
    val entityName: String? = null,
    val entityType: String? = null,
    val serviceId: String? = null,
    /**
     * The registry's evidence that [entityId][AttestationTrustMatch.entityId] identifies this wallet provider alone.
     * Null when the registry gave none,
     * so the match cannot show that another certificate belongs to the same provider.
     */
    val providerEntry: String? = null,
    /** Registry-derived identity of the signed wallet solution, scoped to [providerEntry][AttestationTrustMatch.providerEntry]. */
    val walletSolution: String? = null,
) {
    companion object {
        /** Call only with a decision the caller accepted. */
        fun from(decision: TrustDecision): AttestationTrustMatch {
            val entry = decision.walletProviderEntry()
            return AttestationTrustMatch(
                decision = decision.decision.name,
                sourceId = decision.matchedSource?.sourceId ?: decision.matchedEntity?.sourceId,
                sourceFamily = decision.matchedSource?.sourceFamily?.name,
                sourceAuthenticity = decision.sourceAssurance.authenticityState.name,
                entityId = decision.matchedEntity?.entityId,
                entityName = decision.matchedEntity?.legalName,
                entityType = decision.matchedEntity?.entityType?.name,
                serviceId = decision.matchedService?.serviceId,
                providerEntry = entry?.value,
                walletSolution = entry?.metadata?.get(TrustEvidence.WALLET_SOLUTION)?.takeIf { it.isNotBlank() },
            )
        }

        internal fun issuance(decision: TrustDecision, requireWalletService: Boolean): AttestationTrustMatch? {
            val role = decision.matchedService?.serviceType
            // Even an unfiltered wallet-provider lookup must never authorize a revocation-only service.
            if (role == TrustEvidence.WALLET_REVOCATION) return null
            if (requireWalletService && role != TrustEvidence.WALLET_ISSUANCE) return null
            return from(decision).takeIf { !requireWalletService || it.walletSolution != null }
        }

        /** Only for a consistent wallet provider listing: source, entity and service must belong together. */
        private fun TrustDecision.walletProviderEntry(): TrustEvidence? {
            val source = matchedSource ?: return null
            val entity = matchedEntity ?: return null
            val service = matchedService ?: return null
            if (source.sourceId.isBlank() || entity.entityId.isBlank() || service.serviceId.isBlank() ||
                source.sourceFamily != SourceFamily.LOTE || entity.entityType != TrustedEntityType.WALLET_PROVIDER ||
                source.sourceId != entity.sourceId || source.sourceId != service.sourceId ||
                entity.entityId != service.entityId
            ) return null
            return evidence.singleOrNull { it.type == TrustEvidence.WALLET_PROVIDER_ENTRY }?.takeIf { it.value.isNotBlank() }
        }
    }
}
