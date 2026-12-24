package id.walt.scim.engine

import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.json.getIgnoreCase
import id.walt.scim.json.isUnassigned
import id.walt.scim.schema.AttributeDefinition
import id.walt.scim.schema.CommonAttributes
import id.walt.scim.schema.Mutability
import id.walt.scim.schema.ResourceTypeDefinition
import id.walt.scim.schema.SchemaDefinition
import id.walt.scim.schema.ScimSchemaRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * `mutability` handling for POST and PUT (RFC 7643 §7, RFC 7644 §3.3 and §3.5.1).
 *
 * - Create: readOnly values sent by the client are ignored.
 * - Replace: readOnly values keep their stored value; immutable values may be set once and must not change;
 *   writeOnly values (such as `password`) keep their stored value when the client leaves them out (a design
 *   decision: clearing them would wipe passwords on every full-replace update); readWrite values the client leaves
 *   out are cleared.
 */
internal class MutabilityRules(private val registry: ScimSchemaRegistry) {

    /** Removes readOnly attributes and sub-attributes from client input. */
    fun stripReadOnly(type: ResourceTypeDefinition, json: JsonObject): JsonObject =
        mapContainers(type, json) { schema, container -> stripContainer(schema, container) }

    /** Builds the stored form for a PUT from the client's [incoming] document and the [stored] one. */
    fun mergeForReplace(type: ResourceTypeDefinition, stored: JsonObject, incoming: JsonObject): JsonObject {
        val stripped = stripReadOnly(type, incoming)
        val result = LinkedHashMap<String, JsonElement>(stripped)

        for ((schema, urn) in schemasOf(type)) {
            val storedContainer = containerOf(stored, urn) ?: continue
            val newContainer = LinkedHashMap(containerOf(JsonObject(result), urn) ?: JsonObject(emptyMap()))

            for (attribute in schema.attributes) {
                val oldValue = storedContainer.getIgnoreCase(attribute.name)
                val newValue = newContainer[attribute.name]
                when (attribute.mutability) {
                    Mutability.READ_ONLY -> keepStored(newContainer, attribute.name, oldValue)
                    Mutability.WRITE_ONLY -> if (newValue.isUnassigned()) keepStored(newContainer, attribute.name, oldValue)
                    Mutability.IMMUTABLE -> {
                        if (!oldValue.isUnassigned() && !newValue.isUnassigned() && oldValue != newValue) {
                            throw ScimException.badRequest(ScimType.MUTABILITY, "${attribute.name} is immutable")
                        }
                        if (newValue.isUnassigned()) keepStored(newContainer, attribute.name, oldValue)
                    }
                    Mutability.READ_WRITE -> if (attribute.isComplex && !attribute.multiValued) {
                        keepProtectedSubAttributes(attribute, oldValue as? JsonObject, newContainer)
                    }
                }
            }

            if (urn == null) {
                result.clear()
                result.putAll(newContainer)
            } else if (newContainer.isNotEmpty()) {
                result[urn] = JsonObject(newContainer)
            }
        }
        return JsonObject(result)
    }

    /** Required attributes of the core schema must be present (RFC 7643 §2.2). */
    fun checkRequired(type: ResourceTypeDefinition, json: JsonObject) {
        for (attribute in registry.coreSchema(type).attributes) {
            if (attribute.required && json.getIgnoreCase(attribute.name).isUnassigned()) {
                throw ScimException.badRequest(ScimType.INVALID_VALUE, "${attribute.name} is required")
            }
        }
    }

    private fun keepStored(container: MutableMap<String, JsonElement>, name: String, stored: JsonElement?) {
        if (stored.isUnassigned()) container.remove(name) else container[name] = stored!!
    }

    /** readOnly, immutable and writeOnly sub-attributes of a singular complex value survive a PUT. */
    private fun keepProtectedSubAttributes(
        attribute: AttributeDefinition,
        stored: JsonObject?,
        container: MutableMap<String, JsonElement>,
    ) {
        if (stored == null) return
        val protectedSubs = attribute.subAttributes.filter { it.mutability != Mutability.READ_WRITE }
        if (protectedSubs.isEmpty()) return
        val current = LinkedHashMap((container[attribute.name] as? JsonObject) ?: JsonObject(emptyMap()))
        for (sub in protectedSubs) {
            val oldValue = stored.getIgnoreCase(sub.name)
            val newValue = current[sub.name]
            when (sub.mutability) {
                Mutability.IMMUTABLE -> if (!oldValue.isUnassigned() && !newValue.isUnassigned() && oldValue != newValue) {
                    throw ScimException.badRequest(ScimType.MUTABILITY, "${attribute.name}.${sub.name} is immutable")
                }
                else -> Unit
            }
            if (sub.mutability == Mutability.READ_ONLY || newValue.isUnassigned()) keepStored(current, sub.name, oldValue)
        }
        if (current.isEmpty()) container.remove(attribute.name) else container[attribute.name] = JsonObject(current)
    }

    private fun stripContainer(schema: SchemaDefinition, container: JsonObject): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, value) in container) {
            val attribute = schema.attribute(key)
            when {
                attribute == null -> out[key] = value
                attribute.mutability == Mutability.READ_ONLY -> Unit
                attribute.isComplex -> stripSubAttributes(attribute, value)?.let { out[key] = it }
                else -> out[key] = value
            }
        }
        return JsonObject(out)
    }

    private fun stripSubAttributes(attribute: AttributeDefinition, value: JsonElement): JsonElement? {
        fun strip(obj: JsonObject): JsonObject? = obj.filterKeys { key ->
            attribute.subAttribute(key)?.mutability != Mutability.READ_ONLY
        }.takeIf { it.isNotEmpty() }?.let(::JsonObject)
        return when (value) {
            is JsonObject -> strip(value)
            is JsonArray -> JsonArray(value.mapNotNull { if (it is JsonObject) strip(it) else it }).takeIf { it.isNotEmpty() }
            else -> value
        }
    }

    /** Pairs of schema and its container key: null for the core schema, the URN for extensions. */
    private fun schemasOf(type: ResourceTypeDefinition): List<Pair<SchemaDefinition, String?>> =
        listOf(registry.coreSchema(type) to null) +
            type.extensions.mapNotNull { ext -> registry.schema(ext.schemaUrn)?.let { it to it.id } }

    private fun containerOf(json: JsonObject, urn: String?): JsonObject? =
        if (urn == null) json else json.getIgnoreCase(urn) as? JsonObject

    private fun mapContainers(
        type: ResourceTypeDefinition,
        json: JsonObject,
        transform: (SchemaDefinition, JsonObject) -> JsonObject,
    ): JsonObject {
        val core = registry.coreSchema(type)
        val out = LinkedHashMap<String, JsonElement>()
        val coreOnly = JsonObject(json.filterKeys { key ->
            CommonAttributes.isCommon(key) || type.extensions.none { it.schemaUrn.equals(key, ignoreCase = true) }
        })
        out.putAll(transform(core, coreOnly))
        for (extension in type.extensions) {
            val schema = registry.schema(extension.schemaUrn) ?: continue
            val container = json.getIgnoreCase(extension.schemaUrn) as? JsonObject ?: continue
            val transformed = transform(schema, container)
            if (transformed.isNotEmpty()) out[schema.id] = transformed
        }
        return JsonObject(out)
    }
}
