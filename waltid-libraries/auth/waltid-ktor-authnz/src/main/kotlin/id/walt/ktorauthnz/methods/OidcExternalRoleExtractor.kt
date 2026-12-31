package id.walt.ktorauthnz.methods

import id.walt.ktorauthnz.methods.config.OidcAuthConfiguration
import id.walt.ktorauthnz.methods.sessiondata.OidcExternalRoles
import kotlinx.serialization.json.*

object OidcExternalRoleExtractor {

    fun extract(
        idTokenPayload: JsonObject,
        config: OidcAuthConfiguration,
        issuer: String,
        subject: String,
    ): OidcExternalRoles? {
        val extractionConfig = config.externalRoleExtraction
        if (!extractionConfig.enabled) {
            return null
        }

        val realmRoles = resolvePath(idTokenPayload, extractionConfig.realmRolesClaimPath)
            ?.asStringSet()
            ?: emptySet()

        val configuredClientId = extractionConfig.clientId ?: config.clientId
        val clientRolesRoot = resolvePath(idTokenPayload, extractionConfig.clientRolesClaimPath) as? JsonObject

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

    /** [path] is the name of a claim, which may itself contain dots (`https://example.com/roles`), or a dotted path. */
    private fun resolvePath(input: JsonObject, path: String): JsonElement? {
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
