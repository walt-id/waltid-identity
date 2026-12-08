package id.walt.issuer2.models

import id.walt.issuer2.domain.IssuanceRequest
import id.walt.openid4vci.CredentialFormat
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Kept with the decision for idempotent retries and for ID-token mappings after early approval. */
@Serializable
data class DeferredOfferCompletion(
    val runtimeOverrides: JsonObject? = null,
    val credentials: List<Entry>? = null,
) {
    @Serializable
    data class Entry(val profileId: String, val runtimeOverrides: JsonObject)

    init {
        require((runtimeOverrides != null) != (credentials != null)) { "Supply either runtimeOverrides or credentials" }
        credentials?.let { entries ->
            require(entries.isNotEmpty()) { "credentials must not be empty" }
            require(entries.all { it.profileId.isNotBlank() } && entries.distinctBy { it.profileId }.size == entries.size) {
                "Each targeted profileId must be non-blank and appear once"
            }
        }
    }

    internal fun resolve(requests: List<IssuanceRequest>): Map<String, JsonObject> {
        runtimeOverrides?.let {
            require(requests.size == 1) { "Use credentials to target a multi-credential offer" }
            return mapOf(requests.single().credentialIdentifier to it)
        }
        return requireNotNull(credentials).associate { entry ->
            val request = requests.singleOrNull { it.profileId == entry.profileId }
            requireNotNull(request) { "profileId '${entry.profileId}' must identify exactly one offered credential" }
            request.credentialIdentifier to entry.runtimeOverrides
        }
    }
}

internal fun JsonObject.decodeCompletionOverrides(format: CredentialFormat): CredentialOfferRuntimeOverrides {
    require("subjectId" !in this && "idTokenClaimsMapping" !in this) {
        "subjectId and idTokenClaimsMapping cannot be changed at approval"
    }
    if (format != CredentialFormat.MSO_MDOC) {
        require(keys.none { it in setOf("msoData", "mDocNameSpacesDataMappingConfig", "authorizedTransactionDataTypes") }) {
            "msoData, mDocNameSpacesDataMappingConfig and authorizedTransactionDataTypes require mso_mdoc"
        }
    } else {
        require("selectiveDisclosure" !in this) { "selectiveDisclosure is unsupported for mso_mdoc" }
    }
    // MsoData's compatibility serializer ignores unknown properties at offer creation.
    (this["msoData"] as? JsonObject)?.let { mso ->
        require(mso.keys.all { it in setOf("validFrom", "validUntil", "expectedUpdate") }) { "Unknown msoData field" }
    }
    return Json.decodeFromJsonElement(this)
}
