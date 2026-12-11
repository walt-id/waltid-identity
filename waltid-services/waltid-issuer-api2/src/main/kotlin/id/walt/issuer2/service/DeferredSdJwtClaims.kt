package id.walt.issuer2.service

import id.walt.credentials.issuance.CredentialDataMergeUtils.mergeSDJwtVCPayloadWithMapping
import id.walt.credentials.issuance.issuanceDataFunctions
import id.walt.openid4vci.handlers.credential.SdJwtVcMetadataContext
import id.walt.sdjwt.metadata.type.MetadataIntegrity
import io.github.optimumcode.json.schema.JsonSchema
import io.github.optimumcode.json.schema.SchemaType
import kotlinx.serialization.json.*

private val generatedClaims = setOf("iss", "cnf", "vct", "vct#integrity", "_sd_alg")

// Compared by identity. Credential JSON cannot supply this marker.
private val pendingFunctionValue = JsonPrimitive("pending issuance function")

/** Check independent property constraints on available values. Collection checks the full credential. */
internal suspend fun SdJwtVcMetadataContext.validateApprovalClaimProperties(
    claims: JsonObject,
    mapping: JsonObject?,
    preallocatedStatuses: List<JsonElement>,
    pendingLoginDestinations: Collection<String>,
    explicitClaims: JsonObject?,
) {
    val pendingClaims = pendingLoginDestinations.flatMap { path ->
        val root = loginClaimRoot.find(path)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
        // A recursive, wildcard, or multi-property root can rewrite any top-level claim.
        if (root == null) claims.keys else setOf(root)
    }.toSet()
    val documents = resolved.schemas
    if (documents.isEmpty()) return
    // Login may still change these roots. Only the explicit approval patch is known there.
    val known = JsonObject((claims - pendingClaims) + explicitClaims.orEmpty().filterKeys { it in pendingClaims })
    // Apply the signing path's object merge, array append and jwt: aliases. Dynamic functions
    // depend on the issuance clock or holder, so only their result is unknown.
    val projected = if (mapping.isNullOrEmpty()) known else known.mergeSDJwtVCPayloadWithMapping(
        mapping, emptyMap(), issuanceDataFunctions().mapValues { { pendingFunctionValue } },
    )
    for (document in documents) {
        val metadata = document.metadata
        val schema = metadata["schema"] ?: readDocument(metadata.getValue("schema_uri").jsonPrimitive.content).let { bytes ->
            metadata["schema_uri#integrity"]?.let { MetadataIntegrity.verify(bytes, it.jsonPrimitive.content) }
            Json.parseToJsonElement(bytes.decodeToString())
        }
        val properties = (schema as? JsonObject)?.get("properties") as? JsonObject ?: continue
        for ((claim, property) in properties) {
            if (claim in generatedClaims) continue
            if (claim == "status" && preallocatedStatuses.isNotEmpty()) {
                property.validateApprovalValues(preallocatedStatuses)
            } else {
                projected[claim]?.let { property.validateKnownValue(it, partial = claim in pendingClaims) }
            }
        }
    }
}

// Objects merge with the post-login credential. Validate the supplied members without requiring
// other members that the login mapping can still supply. Scalars and arrays replace the old value.
private fun JsonElement.validateKnownValue(value: JsonElement, partial: Boolean) {
    if (value === pendingFunctionValue) return
    if ((!partial && !value.containsPendingFunction()) || value !is JsonObject || this !is JsonObject) {
        validateApprovalValues(listOf(value))
        return
    }
    for (branch in this["allOf"]?.jsonArray.orEmpty()) {
        branch.validateKnownValue(value, partial)
    }
    val properties = this["properties"] as? JsonObject
    val patterns = this["patternProperties"] as? JsonObject
    // Keep member-name constraints, but omit constraints on members supplied later.
    buildJsonObject {
        this@validateKnownValue["type"]?.let { put("type", it) }
        if (!partial) {
            this@validateKnownValue["required"]?.let { put("required", it) }
            this@validateKnownValue["minProperties"]?.let { put("minProperties", it) }
        }
        this@validateKnownValue["maxProperties"]?.let { put("maxProperties", it) }
        this@validateKnownValue["propertyNames"]?.takeUnless { it.requiresSchemaContext() }
            ?.let { put("propertyNames", it) }
        if (this@validateKnownValue["additionalProperties"] == JsonPrimitive(false)) {
            properties?.let { put("properties", JsonObject(it.mapValues { JsonPrimitive(true) })) }
            patterns?.let { put("patternProperties", JsonObject(it.mapValues { JsonPrimitive(true) })) }
            put("additionalProperties", false)
        }
    }.validateApprovalValues(listOf(value))

    val patternMatchedNames = mutableSetOf<String>()
    for ((pattern, schema) in patterns.orEmpty()) {
        val nameSchema = buildJsonObject { put("pattern", pattern) }
        val matcher = JsonSchema.fromDefinition(nameSchema.toString(), SchemaType.DRAFT_2020_12)
        for ((name, member) in value) {
            if (matcher.validate(JsonPrimitive(name)) {}) {
                patternMatchedNames += name
                schema.validateKnownValue(member, partial)
            }
        }
    }
    val additional = this["additionalProperties"]
    for ((name, member) in value) {
        val memberSchema = properties?.get(name)
            ?: additional?.takeUnless { name in patternMatchedNames }
        memberSchema?.validateKnownValue(member, partial)
    }
}

private fun JsonElement.containsPendingFunction(): Boolean =
    this === pendingFunctionValue || (this is JsonObject && values.any { it.containsPendingFunction() })

private fun JsonElement.validateApprovalValues(values: List<JsonElement>) {
    if (requiresSchemaContext()) return
    val schema = JsonSchema.fromDefinition(toString(), SchemaType.DRAFT_2020_12)
    require(values.all { schema.validate(it) {} }) {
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
