package id.walt.issuer2.service

import id.walt.openid4vci.handlers.credential.SdJwtVcMetadataContext
import id.walt.sdjwt.metadata.type.MetadataIntegrity
import io.github.optimumcode.json.schema.JsonSchema
import io.github.optimumcode.json.schema.SchemaType
import kotlinx.serialization.json.*

private val generatedClaims = setOf("iss", "cnf", "vct", "vct#integrity", "_sd_alg", "iat", "nbf", "exp", "jti", "status")

/** Check independent property constraints on available values. Collection checks the full credential. */
internal suspend fun SdJwtVcMetadataContext.validateApprovalClaimProperties(
    claims: JsonObject,
    mappedClaims: Set<String>,
) {
    for (document in resolved.schemas) {
        val metadata = document.metadata
        val schema = metadata["schema"] ?: readDocument(metadata.getValue("schema_uri").jsonPrimitive.content).let { bytes ->
            metadata["schema_uri#integrity"]?.let { MetadataIntegrity.verify(bytes, it.jsonPrimitive.content) }
            Json.parseToJsonElement(bytes.decodeToString())
        }
        val properties = (schema as? JsonObject)?.get("properties") as? JsonObject ?: continue
        for ((claim, property) in properties) {
            if (claim in generatedClaims || claim in mappedClaims || property.requiresSchemaContext()) continue
            val value = claims[claim] ?: continue
            require(JsonSchema.fromDefinition(property.toString(), SchemaType.DRAFT_2020_12).validate(value) {}) {
                "Approved claims violate the credential type schema"
            }
        }
    }
}

private fun JsonElement.requiresSchemaContext(): Boolean = when (this) {
    is JsonObject -> keys.any { it in setOf("\$ref", "\$dynamicRef", "\$recursiveRef", "\$schema") } ||
        values.any { it.requiresSchemaContext() }
    is JsonArray -> any { it.requiresSchemaContext() }
    else -> false
}
