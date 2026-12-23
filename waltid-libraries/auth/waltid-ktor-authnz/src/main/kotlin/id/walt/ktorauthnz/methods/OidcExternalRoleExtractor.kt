package id.walt.ktorauthnz.methods

import id.walt.ktorauthnz.methods.config.OidcAuthConfiguration
import id.walt.ktorauthnz.methods.config.OidcExternalRoleExtractionConfiguration
import id.walt.ktorauthnz.methods.sessiondata.OidcExternalRoles
import kotlinx.serialization.json.*

object OidcExternalRoleExtractor {

    fun extract(
        idTokenPayload: JsonObject,
        config: OidcAuthConfiguration,
        issuer: String,
        subject: String,
    ): OidcExternalRoles? = extract(idTokenPayload, config.externalRoleExtraction, config.clientId, issuer, subject)

    /**
     * The roles in the claims [payload] of a token, as [extractionConfig] locates them; null if extraction is off.
     * Client roles are kept only for [OidcExternalRoleExtractionConfiguration.clientId], or else [defaultClientId].
     */
    fun extract(
        payload: JsonObject,
        extractionConfig: OidcExternalRoleExtractionConfiguration,
        defaultClientId: String?,
        issuer: String,
        subject: String,
    ): OidcExternalRoles? {
        if (!extractionConfig.enabled) {
            return null
        }

        val realmRoles = resolvePath(payload, extractionConfig.realmRolesClaimPath)
            ?.asStringSet()
            ?: emptySet()

        val configuredClientId = extractionConfig.clientId ?: defaultClientId
        val clientRolesRoot = resolvePath(payload, extractionConfig.clientRolesClaimPath) as? JsonObject

        val allClientRoles = clientRolesRoot
            ?.mapValues { (_, value) ->
                (value as? JsonObject)?.get("roles")?.asStringSet().orEmpty()
            }
            .orEmpty()
            .filterValues { it.isNotEmpty() }

        val clientRoles = allClientRoles
            .filterKeys { it == configuredClientId }

        return OidcExternalRoles(
            issuer = issuer,
            subject = subject,
            realmRoles = realmRoles,
            clientRoles = clientRoles,
        )
    }

    /**
     * The claim at [path] in [input]: the name of a claim, which may itself contain dots (`https://example.com/roles`),
     * or a dotted path into nested objects. Null if there is none.
     */
    fun resolvePath(input: JsonObject, path: String): JsonElement? {
        if (path.isBlank()) return null
        input[path]?.let { return it }

        val segments = path.split('.')
        var current: JsonElement = input
        for (segment in segments) {
            current = (current as? JsonObject)?.get(segment) ?: return null
        }
        return current
    }

    /** Role names are strings: `null`, numbers, booleans and objects in the list are no roles, not even as text. */
    private fun JsonElement.asStringSet(): Set<String> = when (this) {
        is JsonArray -> mapNotNull { (it as? JsonPrimitive)?.takeIf { role -> role.isString }?.content }.toSet()
        else -> emptySet()
    }
}
