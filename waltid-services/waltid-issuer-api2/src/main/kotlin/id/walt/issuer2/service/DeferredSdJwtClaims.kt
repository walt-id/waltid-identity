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
    pendingLoginDestinations: Collection<String>,
    explicitClaims: JsonObject?,
) {
    val pendingClaims = pendingLoginDestinations.flatMap { path ->
        val root = loginClaimRoot.find(path)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
        // A recursive, wildcard, or multi-property root can rewrite any top-level claim.
        if (root == null) claims.keys else setOf(root)
    }.toSet()
    for (document in resolved.schemas) {
        val metadata = document.metadata
        val schema = metadata["schema"] ?: readDocument(metadata.getValue("schema_uri").jsonPrimitive.content).let { bytes ->
            metadata["schema_uri#integrity"]?.let { MetadataIntegrity.verify(bytes, it.jsonPrimitive.content) }
            Json.parseToJsonElement(bytes.decodeToString())
        }
        val properties = (schema as? JsonObject)?.get("properties") as? JsonObject ?: continue
        for ((claim, property) in properties) {
            if (claim in generatedClaims || claim in mappedClaims) continue
            if (claim in pendingClaims) {
                explicitClaims?.get(claim)?.let { property.validateExplicitPatch(it) }
            } else {
                claims[claim]?.let { property.validateApprovalValue(it) }
            }
        }
    }
}

// Objects merge with the post-login credential. Validate the supplied members without requiring
// other members that the login mapping can still supply. Scalars and arrays replace the old value.
private fun JsonElement.validateExplicitPatch(value: JsonElement) {
    if (value !is JsonObject || this !is JsonObject) {
        validateApprovalValue(value)
        return
    }
    val properties = this["properties"] as? JsonObject
    val patterns = this["patternProperties"] as? JsonObject
    // Keep member-name constraints, but omit constraints on members supplied later.
    buildJsonObject {
        this@validateExplicitPatch["type"]?.let { put("type", it) }
        this@validateExplicitPatch["maxProperties"]?.let { put("maxProperties", it) }
        this@validateExplicitPatch["propertyNames"]?.takeUnless { it.requiresSchemaContext() }
            ?.let { put("propertyNames", it) }
        if (this@validateExplicitPatch["additionalProperties"] == JsonPrimitive(false)) {
            properties?.let { put("properties", JsonObject(it.mapValues { JsonPrimitive(true) })) }
            patterns?.let { put("patternProperties", JsonObject(it.mapValues { JsonPrimitive(true) })) }
            put("additionalProperties", false)
        }
    }.validateApprovalValue(value)

    val patternMatchedNames = mutableSetOf<String>()
    for ((pattern, schema) in patterns.orEmpty()) {
        val nameSchema = buildJsonObject { put("pattern", pattern) }
        val matcher = JsonSchema.fromDefinition(nameSchema.toString(), SchemaType.DRAFT_2020_12)
        for ((name, member) in value) {
            if (matcher.validate(JsonPrimitive(name)) {}) {
                patternMatchedNames += name
                schema.validateExplicitPatch(member)
            }
        }
    }
    val additional = this["additionalProperties"]
    for ((name, member) in value) {
        val memberSchema = properties?.get(name)
            ?: additional?.takeUnless { name in patternMatchedNames }
        memberSchema?.validateExplicitPatch(member)
    }
}

private fun JsonElement.validateApprovalValue(value: JsonElement) {
    if (requiresSchemaContext()) return
    require(JsonSchema.fromDefinition(toString(), SchemaType.DRAFT_2020_12).validate(value) {}) {
        "Approved claims violate the credential type schema"
    }
}

private fun JsonElement.requiresSchemaContext(): Boolean = when (this) {
    is JsonObject -> keys.any { it in setOf("\$ref", "\$dynamicRef", "\$recursiveRef", "\$schema") } ||
        values.any { it.requiresSchemaContext() }
    is JsonArray -> any { it.requiresSchemaContext() }
    else -> false
}

private val loginClaimRoot = Regex("""^\$(?:\.([A-Za-z0-9_-]+)|\['([A-Za-z0-9_-]+)'\]|\["([A-Za-z0-9_-]+)"\])(?=\.|\[|$)""")
