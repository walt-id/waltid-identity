package id.walt.scim.document

import id.walt.scim.json.getIgnoreCase
import id.walt.scim.path.AttributePath
import id.walt.scim.schema.CommonAttributes
import id.walt.scim.schema.ResourceTypeDefinition
import id.walt.scim.schema.ScimSchemaRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A SCIM resource as a schema-described JSON document.
 *
 * Keys of registered attributes are stored in their canonical spelling; everything else is kept as received.
 * Lookups by [AttributePath] are case-insensitive. The document is immutable: changes produce a new instance.
 *
 * [json] is the full stored form, including `writeOnly` values such as `password` and any opaque data. Use the
 * renderer in the engine to produce a client response; never return [json] to a client directly.
 */
class ScimDocument internal constructor(
    val resourceType: ResourceTypeDefinition,
    val json: JsonObject,
    private val registry: ScimSchemaRegistry,
) {
    val id: String? get() = (json[CommonAttributes.ID] as? JsonPrimitive)?.contentOrNull

    val externalId: String? get() = (json[CommonAttributes.EXTERNAL_ID] as? JsonPrimitive)?.contentOrNull

    val schemas: List<String>
        get() = (json[CommonAttributes.SCHEMAS] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: emptyList()

    /** The value at [path], or null if unassigned. For a sub-attribute of a multi-valued attribute, an array. */
    operator fun get(path: AttributePath): JsonElement? {
        val container = containerFor(path) ?: return null
        val value = container.getIgnoreCase(path.name) ?: return null
        val sub = path.subAttribute ?: return value
        return when (value) {
            is JsonObject -> value.getIgnoreCase(sub)
            is JsonArray -> JsonArray(value.mapNotNull { (it as? JsonObject)?.getIgnoreCase(sub) })
                .takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    /** The container object for an extension schema, if present. */
    fun extension(urn: String): JsonObject? = json.getIgnoreCase(urn) as? JsonObject

    /** The value of a simple string attribute of the core schema, for example `userName`. */
    fun string(name: String): String? =
        (json.getIgnoreCase(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The `active` attribute, defaulting to true when unassigned (RFC 7643 §4.1.1). */
    val active: Boolean
        get() = (json.getIgnoreCase("active") as? JsonPrimitive)?.let { it.content.toBooleanStrictOrNull() } ?: true

    /**
     * Client-supplied data that matches no registered attribute or schema, kept under
     * [UnknownAttributePolicy.PRESERVE_OPAQUE]. It is never validated and must never be treated as
     * authorization state (roles, permissions, entitlements or credential status).
     */
    val opaque: JsonObject
        get() = JsonObject(json.filterKeys { !isRegisteredTopLevelKey(it) })

    internal fun isRegisteredTopLevelKey(key: String): Boolean =
        CommonAttributes.isCommon(key) ||
            registry.coreSchema(resourceType).attribute(key) != null ||
            resourceType.extensions.any { it.schemaUrn.equals(key, ignoreCase = true) }

    internal fun withJson(newJson: JsonObject): ScimDocument = ScimDocument(resourceType, newJson, registry)

    private fun containerFor(path: AttributePath): JsonObject? {
        val urn = path.schemaUrn
        return if (urn == null || urn.equals(resourceType.schemaUrn, ignoreCase = true)) json else extension(urn)
    }

    override fun equals(other: Any?): Boolean =
        other is ScimDocument && other.resourceType.id == resourceType.id && other.json == json

    override fun hashCode(): Int = 31 * resourceType.id.hashCode() + json.hashCode()

    override fun toString(): String = "ScimDocument(${resourceType.id}, id=$id)"

    companion object {
        /**
         * Wraps JSON a store returned. Stores only hand back documents the library wrote, so no validation happens
         * here.
         */
        fun fromStore(registry: ScimSchemaRegistry, resourceType: ResourceTypeDefinition, json: JsonObject) =
            ScimDocument(resourceType, json, registry)
    }
}
