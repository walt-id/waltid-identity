package id.walt.openid4vci.attestation

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

/**
 * The trust-registry entry that admitted an attestation signer: which trust list ([sourceId]) and which listed
 * entity and service. Public trust-list data only, no certificates or keys.
 *
 * Absent when a configured key or trust anchor admitted the signer without a registry.
 *
 * Declared before any issuer writes it, so a node that updates a stored session keeps what a newer node recorded.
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
)
