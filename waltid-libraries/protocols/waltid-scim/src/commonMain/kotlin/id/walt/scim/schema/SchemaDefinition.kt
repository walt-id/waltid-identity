package id.walt.scim.schema

import id.walt.scim.ScimUrns
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A schema (RFC 7643 §7), identified by its URN. */
data class SchemaDefinition(
    val id: String,
    val name: String,
    val description: String,
    val attributes: List<AttributeDefinition>,
) {
    init {
        require(id.startsWith("urn:", ignoreCase = true)) { "Schema id must be a URN: $id" }
        val duplicates = attributes.groupBy { it.name.lowercase() }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Duplicate attribute names in $id: $duplicates" }
    }

    /** Case-insensitive attribute lookup. */
    fun attribute(name: String): AttributeDefinition? =
        attributes.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** The Schema resource served by `/Schemas` (RFC 7643 §7). */
    fun toJson(location: String?): JsonObject = buildJsonObject {
        put("schemas", JsonArray(listOf(JsonPrimitive(ScimUrns.SCHEMA))))
        put("id", id)
        put("name", name)
        put("description", description)
        put("attributes", JsonArray(attributes.map { it.toJson() }))
        put("meta", buildJsonObject {
            put("resourceType", "Schema")
            location?.let { put("location", it) }
        })
    }
}

/** A schema extension attached to a resource type (RFC 7643 §6). */
data class SchemaExtension(val schemaUrn: String, val required: Boolean = false)

/** A resource type (RFC 7643 §6), for example User at `/Users`. */
data class ResourceTypeDefinition(
    val id: String,
    val name: String = id,
    val endpoint: String,
    val description: String,
    val schemaUrn: String,
    val extensions: List<SchemaExtension> = emptyList(),
) {
    init {
        require(endpoint.startsWith("/")) { "Endpoint must start with '/': $endpoint" }
    }

    /** All schema URNs a resource of this type may carry: the core schema first, then extensions. */
    val allSchemaUrns: List<String> get() = listOf(schemaUrn) + extensions.map { it.schemaUrn }

    fun hasExtension(urn: String): Boolean = extensions.any { it.schemaUrn.equals(urn, ignoreCase = true) }

    fun toJson(location: String?): JsonObject = buildJsonObject {
        put("schemas", JsonArray(listOf(JsonPrimitive(ScimUrns.RESOURCE_TYPE))))
        put("id", id)
        put("name", name)
        put("endpoint", endpoint)
        put("description", description)
        put("schema", schemaUrn)
        if (extensions.isNotEmpty()) {
            put("schemaExtensions", JsonArray(extensions.map {
                buildJsonObject {
                    put("schema", it.schemaUrn)
                    put("required", it.required)
                }
            }))
        }
        put("meta", buildJsonObject {
            put("resourceType", "ResourceType")
            location?.let { put("location", it) }
        })
    }
}
