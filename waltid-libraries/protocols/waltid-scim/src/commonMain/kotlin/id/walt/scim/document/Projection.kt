package id.walt.scim.document

import id.walt.scim.path.AttributePath
import id.walt.scim.schema.AttributeDefinition
import id.walt.scim.schema.CommonAttributes
import id.walt.scim.schema.ResourceTypeDefinition
import id.walt.scim.schema.Returned
import id.walt.scim.schema.ScimSchemaRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The `attributes` and `excludedAttributes` query parameters (RFC 7644 §3.9).
 * If both are given, [attributes] wins (a design decision; the RFC does not define the combination).
 */
data class Projection(
    val attributes: List<AttributePath> = emptyList(),
    val excludedAttributes: List<AttributePath> = emptyList(),
) {
    companion object {
        val DEFAULT = Projection()

        /** Parses the comma-separated query parameter values. */
        fun parse(attributes: String?, excludedAttributes: String?, knownSchemaUrns: Collection<String>): Projection {
            fun split(raw: String?) = raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?.map { AttributePath.parse(it, knownSchemaUrns) } ?: emptyList()
            return Projection(split(attributes), split(excludedAttributes))
        }
    }
}

/**
 * Produces the client representation of a document: applies `returned` (RFC 7643 §7) and the [Projection],
 * and inserts `meta`. `returned: never` values such as `password` never leave this function.
 */
class DocumentRenderer(private val registry: ScimSchemaRegistry) {

    fun render(document: ScimDocument, meta: JsonObject, projection: Projection = Projection.DEFAULT): JsonObject {
        val type = document.resourceType
        val coreSchema = registry.coreSchema(type)
        val p = normalize(type, projection)
        val out = LinkedHashMap<String, JsonElement>()

        // schemas is not an attribute and is always returned.
        document.json[CommonAttributes.SCHEMAS]?.let { out[CommonAttributes.SCHEMAS] = it }

        for ((key, value) in document.json) {
            if (key == CommonAttributes.SCHEMAS || key == CommonAttributes.META) continue
            val common = CommonAttributes.find(key)
            val coreAttribute = coreSchema.attribute(key)
            val extension = type.extensions.firstOrNull { it.schemaUrn.equals(key, ignoreCase = true) }
            when {
                common != null ->
                    project(common, AttributePath(null, common.name), value, p)?.let { out[key] = it }
                coreAttribute != null ->
                    project(coreAttribute, AttributePath(null, coreAttribute.name), value, p)?.let { out[key] = it }
                extension != null && value is JsonObject -> {
                    val schema = registry.schema(extension.schemaUrn) ?: continue
                    val inner = LinkedHashMap<String, JsonElement>()
                    for ((innerKey, innerValue) in value) {
                        val attribute = schema.attribute(innerKey)
                        val path = AttributePath(schema.id, attribute?.name ?: innerKey)
                        val projected = if (attribute != null) project(attribute, path, innerValue, p)
                        else projectOpaque(path, innerValue, p)
                        projected?.let { inner[innerKey] = it }
                    }
                    if (inner.isNotEmpty()) out[key] = JsonObject(inner)
                }
                else -> projectOpaque(AttributePath(null, key), value, p)?.let { out[key] = it }
            }
        }

        project(CommonAttributes.meta, AttributePath(null, CommonAttributes.META), meta, p)
            ?.let { out[CommonAttributes.META] = it }
        return JsonObject(out)
    }

    /** Core-schema paths are compared without their URN, so `urn:…:User:userName` equals `userName`. */
    private fun normalize(type: ResourceTypeDefinition, projection: Projection): Projection {
        fun AttributePath.norm() =
            if (schemaUrn != null && schemaUrn.equals(type.schemaUrn, ignoreCase = true)) copy(schemaUrn = null) else this
        return Projection(projection.attributes.map { it.norm() }, projection.excludedAttributes.map { it.norm() })
    }

    private fun project(
        definition: AttributeDefinition,
        path: AttributePath,
        value: JsonElement,
        p: Projection,
    ): JsonElement? {
        if (definition.returned == Returned.NEVER) return null
        val always = definition.returned == Returned.ALWAYS

        val selectedSubs: Set<String>? // null = all sub-attributes
        if (always) {
            selectedSubs = null
        } else if (p.attributes.isNotEmpty()) {
            val whole = p.attributes.any { it.subAttribute == null && it.sameAs(path) }
            val subs = p.attributes.filter { it.subAttribute != null && it.parent.sameAs(path) }
                .map { it.subAttribute!!.lowercase() }.toSet()
            selectedSubs = when {
                whole -> null
                subs.isNotEmpty() -> subs
                else -> return null
            }
        } else {
            if (definition.returned == Returned.REQUEST) return null
            if (p.excludedAttributes.any { it.subAttribute == null && it.sameAs(path) }) return null
            val excludedSubs = p.excludedAttributes.filter { it.subAttribute != null && it.parent.sameAs(path) }
                .map { it.subAttribute!!.lowercase() }.toSet()
            return filterSubAttributes(definition, value) { sub ->
                sub.lowercase() !in excludedSubs
            }
        }

        return filterSubAttributes(definition, value) { sub ->
            selectedSubs == null || sub.lowercase() in selectedSubs ||
                definition.subAttribute(sub)?.returned == Returned.ALWAYS
        }
    }

    /** Drops `returned: never` sub-attributes and those [keep] rejects. Returns null if nothing is left. */
    private fun filterSubAttributes(
        definition: AttributeDefinition,
        value: JsonElement,
        keep: (String) -> Boolean,
    ): JsonElement? {
        if (!definition.isComplex) return value
        fun filterObject(obj: JsonObject): JsonObject? {
            val filtered = obj.filter { (key, _) ->
                val sub = definition.subAttribute(key)
                (sub == null || sub.returned != Returned.NEVER) && keep(key)
            }
            return if (filtered.isEmpty()) null else JsonObject(filtered)
        }
        return when (value) {
            is JsonObject -> filterObject(value)
            is JsonArray -> JsonArray(value.mapNotNull { if (it is JsonObject) filterObject(it) else it })
                .takeIf { it.isNotEmpty() }
            else -> value
        }
    }

    /** Opaque data has `returned: default` semantics (RFC 7643 §2.2). */
    private fun projectOpaque(path: AttributePath, value: JsonElement, p: Projection): JsonElement? = when {
        p.attributes.isNotEmpty() -> value.takeIf { p.attributes.any { it.parent.sameAs(path) } }
        p.excludedAttributes.any { it.subAttribute == null && it.sameAs(path) } -> null
        else -> value
    }
}
