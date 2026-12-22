package id.waltid.openid4vci.wallet.credential

import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata
import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/**
 * One [Credential Request](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html#section-8.2)
 * can return multiple cards for this target. Match saved IDs to the target before counting copies.
 *
 * @constructor Pair the selected configuration with the dataset identified by the grant, when supplied.
 */
@Serializable
data class CredentialIssuanceTarget(
    /** Key in the credential issuer's supported configurations. */
    val credentialConfigurationId: String,
    /** Issuer dataset ID from the token grant, or null for a configuration-only request. Keep this value private. */
    val credentialIdentifier: String? = null,
)

/** Protocol operations shared by stateless wallet handlers and retained mobile sessions. */
object CredentialRequestBuilder {
    /** Prefer advertised authorization_details support; otherwise use the selected configurations' scopes. */
    fun authorizationScope(
        metadata: CredentialIssuerMetadata,
        configurationIds: List<String>,
        authorizationServerMetadata: AuthorizationServerMetadata,
    ): String? {
        require(configurationIds.isNotEmpty()) { "At least one credential configuration must be selected" }
        val configurations = configurationIds.distinct().map {
            requireNotNull(metadata.credentialConfigurationsSupported[it]) { "Unknown credential configuration '$it'" }
        }
        if ("openid_credential" in authorizationServerMetadata.authorizationDetailsTypesSupported.orEmpty()) return null
        return configurations.map { configuration ->
            requireNotNull(configuration.scope?.takeIf(String::isNotBlank)) {
                "Issuer must advertise openid_credential authorization details or scopes for every selected credential"
            }
        }.distinct().joinToString(" ")
    }

    /** Narrow an already-authorized offer when supported; the pre-authorized code needs no extra selector. */
    fun preAuthorizedTokenParameters(
        metadata: CredentialIssuerMetadata,
        configurationIds: List<String>,
        authorizationServerMetadata: AuthorizationServerMetadata,
    ): Map<String, String> {
        require(configurationIds.isNotEmpty()) { "At least one credential configuration must be selected" }
        val configurations = configurationIds.distinct().map {
            requireNotNull(metadata.credentialConfigurationsSupported[it]) { "Unknown credential configuration '$it'" }
        }
        if ("openid_credential" !in authorizationServerMetadata.authorizationDetailsTypesSupported.orEmpty()) {
            // Partial scope lists could accidentally narrow away an accepted configuration.
            val scopes = configurations.map { it.scope?.takeIf(String::isNotBlank) ?: return emptyMap() }
            return buildMap {
                put("scope", scopes.distinct().joinToString(" "))
                if (!metadata.authorizationServers.isNullOrEmpty()) put("resource", metadata.credentialIssuer)
            }
        }
        val details = buildJsonArray {
            configurationIds.distinct().forEach { configurationId ->
                add(buildJsonObject {
                    put("type", "openid_credential")
                    put("credential_configuration_id", configurationId)
                    if (!metadata.authorizationServers.isNullOrEmpty()) {
                        put("locations", buildJsonArray { add(metadata.credentialIssuer) })
                    }
                })
            }
        }
        return mapOf("authorization_details" to details.toString())
    }

    fun build(target: CredentialIssuanceTarget, jwtProofs: List<String>? = null): JsonObject = buildJsonObject {
        require(target.credentialConfigurationId.isNotBlank()) { "Credential configuration must not be blank" }
        if (target.credentialIdentifier != null) {
            require(target.credentialIdentifier.isNotBlank()) { "Credential identifier must not be blank" }
            put("credential_identifier", target.credentialIdentifier)
        } else put("credential_configuration_id", target.credentialConfigurationId)
        jwtProofs?.let {
            require(it.isNotEmpty() && it.none(String::isBlank)) { "Supply a non-empty collection of JWT proofs" }
            putJsonObject("proofs") { put("jwt", JsonArray(it.map(::JsonPrimitive))) }
        }
    }

    fun validateBatchSize(metadata: CredentialIssuerMetadata, count: Int) {
        require(count >= 1) { "At least one holder binding is required" }
        if (count == 1) return
        val limit = requireNotNull(metadata.batchCredentialIssuance) { "Issuer does not advertise batch issuance" }.batchSize
        require(count <= limit) { "Requested batch size $count exceeds issuer limit $limit" }
    }

    /**
     * Resolve dataset ownership across the full grant before narrowing it to a selection or retry.
     * With no issuer context the caller is responsible for matching the grant to the intended issuer.
     */
    fun grantedDatasets(issuer: String?, details: List<AuthorizationDetail>): List<CredentialIssuanceTarget> {
        val owners = mutableMapOf<String, String>()
        for (detail in details) {
            if (detail.type != "openid_credential" || (issuer != null && detail.locations?.contains(issuer) == false)) continue
            val configuration = detail.credentialConfigurationId
            require(configuration.isNotBlank()) { "Missing granted credential configuration" }
            val identifiers = detail.credentialIdentifiers
            require(!identifiers.isNullOrEmpty() && identifiers.none(String::isBlank)) { "Missing granted credential identifiers" }
            for (id in identifiers) {
                require(owners.getOrPut(id) { configuration } == configuration) {
                    "A credential identifier maps to multiple configurations in this grant"
                }
            }
        }
        return owners.map { (id, configuration) -> CredentialIssuanceTarget(configuration, id) }
    }

    /** Only selected and granted targets are returned; token identifiers are never discarded. */
    fun resolveTargets(
        metadata: CredentialIssuerMetadata,
        configurationIds: List<String>,
        authorizationDetails: List<AuthorizationDetail>?,
        scope: String? = null,
    ): List<CredentialIssuanceTarget> {
        require(configurationIds.isNotEmpty()) { "At least one credential configuration must be selected" }
        require(configurationIds.distinct().size == configurationIds.size) { "Credential configurations must be selected once" }
        configurationIds.forEach { require(it in metadata.credentialConfigurationsSupported) { "Unknown credential configuration '$it'" } }
        val targets = if (authorizationDetails?.any { it.type == "openid_credential" } == true) {
            val granted = grantedDatasets(metadata.credentialIssuer, authorizationDetails).groupBy { it.credentialConfigurationId }
            configurationIds.flatMap { granted[it].orEmpty() }
        } else {
            val scopes = scope?.split(' ')?.filter(String::isNotBlank)?.toSet()
            configurationIds.filter { scopes == null || metadata.credentialConfigurationsSupported.getValue(it).scope in scopes }
                .map { CredentialIssuanceTarget(it) }
        }
        require(targets.isNotEmpty()) { "Token grants none of the selected credentials" }
        return targets
    }
}
