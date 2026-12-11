package id.walt.scim.document

import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.json.isUnassigned
import id.walt.scim.schema.AttributeDefinition
import id.walt.scim.schema.AttributeType
import id.walt.scim.schema.CommonAttributes
import id.walt.scim.schema.ResourceTypeDefinition
import id.walt.scim.schema.SchemaDefinition
import id.walt.scim.schema.ScimSchemaRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Turns client JSON into a [ScimDocument]: canonical key spelling for registered attributes, type checks,
 * removal of unassigned values (RFC 7643 §2.5), the unknown-attribute policy, and rejection of keys that differ
 * only in case but carry different values.
 *
 * In lenient mode, `"true"`/`"false"` (any case) are accepted for booleans and numeric strings for numbers, as Entra's
 * default job sends them (design §9.2 row 2). RFC and interop-profile modes reject them with 400 `invalidValue`.
 *
 * At most one value of a multi-valued attribute may be `primary` (RFC 7643 §2.4); more is 400 `invalidValue`.
 *
 * It does not apply `mutability` rules. Those depend on the operation and are enforced by the engine.
 */
class DocumentParser(
    private val registry: ScimSchemaRegistry,
    private val mode: CompatMode = CompatMode.LENIENT,
    private val unknownAttributes: UnknownAttributePolicy = mode.defaultUnknownAttributePolicy,
    /** Values allowed in one multi-valued attribute (design §7.7). */
    private val maxMultiValued: Int = DEFAULT_MAX_MULTI_VALUED,
) {

    fun parse(type: ResourceTypeDefinition, input: JsonObject): ScimDocument {
        val coreSchema = registry.coreSchema(type)
        val body = dedupeCaseInsensitive(input, "")
        val out = LinkedHashMap<String, JsonElement>()
        var declaredSchemas: List<String>? = null

        for ((key, value) in body) {
            when {
                key.equals(CommonAttributes.SCHEMAS, ignoreCase = true) -> declaredSchemas = parseSchemas(value)
                // meta is read-only and always set by the service provider.
                key.equals(CommonAttributes.META, ignoreCase = true) -> Unit
                value.isUnassigned() -> Unit
                key.equals(CommonAttributes.ID, ignoreCase = true) ->
                    out[CommonAttributes.ID] = checkSimple(CommonAttributes.id, value, CommonAttributes.ID)
                key.equals(CommonAttributes.EXTERNAL_ID, ignoreCase = true) ->
                    out[CommonAttributes.EXTERNAL_ID] =
                        checkSimple(CommonAttributes.externalId, value, CommonAttributes.EXTERNAL_ID)
                else -> {
                    val extension = type.extensions.firstOrNull { it.schemaUrn.equals(key, ignoreCase = true) }
                    val coreAttribute = coreSchema.attribute(key)
                    when {
                        extension != null -> {
                            val schema = registry.schema(extension.schemaUrn)!!
                            val container = value as? JsonObject
                                ?: throw invalidValue("Extension ${schema.id} must be a JSON object")
                            val parsed = parseContainer(schema, container)
                            if (parsed.isNotEmpty()) out[schema.id] = JsonObject(parsed)
                        }
                        coreAttribute != null -> parseAttribute(coreAttribute, value, coreAttribute.name)
                            ?.let { out[coreAttribute.name] = it }
                        else -> unknown(key, value)?.let { out[key] = it }
                    }
                }
            }
        }

        out[CommonAttributes.SCHEMAS] = JsonArray(resolveSchemas(type, declaredSchemas, out).map(::JsonPrimitive))
        // Keep "schemas" first for readable output.
        val ordered = LinkedHashMap<String, JsonElement>()
        ordered[CommonAttributes.SCHEMAS] = out.remove(CommonAttributes.SCHEMAS)!!
        ordered.putAll(out)
        return ScimDocument(type, JsonObject(ordered), registry)
    }

    /**
     * Parses a single attribute value against [definition], as used by PATCH for values addressed by a path.
     * Returns null when the value is unassigned.
     */
    fun parseValue(definition: AttributeDefinition, value: JsonElement, path: String): JsonElement? =
        parseAttribute(definition, dedupeCaseInsensitiveElement(value, path), path)

    private fun parseContainer(schema: SchemaDefinition, container: JsonObject): Map<String, JsonElement> {
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, value) in container) {
            if (value.isUnassigned()) continue
            val attribute = schema.attribute(key)
            if (attribute != null) {
                parseAttribute(attribute, value, "${schema.id}:${attribute.name}")?.let { out[attribute.name] = it }
            } else {
                unknown("${schema.id}:$key", value)?.let { out[key] = it }
            }
        }
        return out
    }

    private fun parseAttribute(definition: AttributeDefinition, value: JsonElement, path: String): JsonElement? {
        if (value.isUnassigned()) return null
        if (definition.multiValued) {
            val array = value as? JsonArray
                ?: throw invalidValue("Attribute $path is multi-valued and must be a JSON array")
            if (array.size > maxMultiValued) {
                throw invalidValue("Attribute $path has more than $maxMultiValued values")
            }
            var items = array.mapNotNull { item -> parseSingle(definition, item, path) }
            // Values identified by `value` (Group members) have set semantics: each reference is stored once.
            if (isIdentityKeyed(definition)) items = items.distinctBy { memberKey(it) ?: it }
            if (items.count { isPrimary(it) } > 1) {
                throw invalidValue("Attribute $path has more than one primary value")
            }
            return if (items.isEmpty()) null else JsonArray(items)
        }
        if (value is JsonArray) throw invalidValue("Attribute $path is single-valued and must not be an array")
        return parseSingle(definition, value, path)
    }

    private fun parseSingle(definition: AttributeDefinition, value: JsonElement, path: String): JsonElement? {
        if (value.isUnassigned()) return null
        if (!definition.isComplex) return checkSimple(definition, value, path)

        val obj = value as? JsonObject ?: throw invalidValue("Attribute $path must be a JSON object")
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, subValue) in obj) {
            if (subValue.isUnassigned()) continue
            val sub = definition.subAttribute(key)
            if (sub != null) {
                if (subValue is JsonArray || subValue is JsonObject) {
                    throw invalidValue("Sub-attribute $path.${sub.name} must be a simple value")
                }
                out[sub.name] = checkSimple(sub, subValue, "$path.${sub.name}")
            } else {
                unknown("$path.$key", subValue)?.let { out[key] = it }
            }
        }
        return if (out.isEmpty()) null else JsonObject(out)
    }

    private fun checkSimple(definition: AttributeDefinition, value: JsonElement, path: String): JsonElement {
        val original = value as? JsonPrimitive
        if (original == null || original == JsonNull) throw invalidValue("Attribute $path must be a simple value")
        val primitive = if (mode == CompatMode.LENIENT) coerce(definition.type, original) else original
        val ok = when (definition.type) {
            AttributeType.STRING, AttributeType.REFERENCE, AttributeType.BINARY, AttributeType.DATE_TIME ->
                primitive.isString
            AttributeType.BOOLEAN -> !primitive.isString && primitive.content.toBooleanStrictOrNull() != null
            AttributeType.INTEGER -> !primitive.isString && primitive.content.toLongOrNull() != null
            AttributeType.DECIMAL -> !primitive.isString && primitive.content.toDoubleOrNull() != null
            AttributeType.COMPLEX -> false
        }
        if (!ok) throw invalidValue("Attribute $path must be of type ${definition.type.value}")
        return primitive
    }

    /** Lenient coercion of string booleans and numbers (design §9.2 row 2). */
    private fun coerce(type: AttributeType, value: JsonPrimitive): JsonPrimitive {
        if (!value.isString) return value
        val text = value.content.trim()
        return when (type) {
            AttributeType.BOOLEAN -> when (text.lowercase()) {
                "true" -> JsonPrimitive(true)
                "false" -> JsonPrimitive(false)
                else -> value
            }
            AttributeType.INTEGER -> text.toLongOrNull()?.let { JsonPrimitive(it) } ?: value
            AttributeType.DECIMAL -> text.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: value
            else -> value
        }
    }

    /** Applies the unknown-attribute policy. Returns the value to keep, or null to drop it. */
    private fun unknown(path: String, value: JsonElement): JsonElement? = when (unknownAttributes) {
        UnknownAttributePolicy.PRESERVE_OPAQUE -> value
        UnknownAttributePolicy.DROP -> null
        UnknownAttributePolicy.REJECT ->
            throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "Unknown attribute or schema: $path")
    }

    private fun parseSchemas(value: JsonElement): List<String> {
        val array = value as? JsonArray
            ?: throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "\"schemas\" must be an array of URIs")
        return array.map {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                ?: throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "\"schemas\" must contain only strings")
        }
    }

    private fun resolveSchemas(
        type: ResourceTypeDefinition,
        declared: List<String>?,
        attributes: Map<String, JsonElement>,
    ): List<String> {
        if (declared == null && mode != CompatMode.LENIENT) {
            throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "\"schemas\" is required")
        }
        if (declared != null && declared.none { it.equals(type.schemaUrn, ignoreCase = true) } &&
            mode != CompatMode.LENIENT
        ) {
            throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "\"schemas\" must contain ${type.schemaUrn}")
        }

        val result = LinkedHashSet<String>()
        result += type.schemaUrn
        for (extension in type.extensions) {
            val present = attributes.containsKey(extension.schemaUrn)
            val listed = declared?.any { it.equals(extension.schemaUrn, ignoreCase = true) } == true
            if (present || listed) result += extension.schemaUrn
        }
        for (urn in declared.orEmpty()) {
            val registered = type.allSchemaUrns.any { it.equals(urn, ignoreCase = true) }
            if (!registered) unknown("schemas[$urn]", JsonPrimitive(urn))?.let { result += urn }
        }
        for (extension in type.extensions) {
            if (extension.required && extension.schemaUrn !in attributes) {
                throw invalidValue("Required extension ${extension.schemaUrn} is missing")
            }
        }
        return result.toList()
    }

    /**
     * Rejects keys that differ only in case and carry different values, at every level. Identical duplicates are
     * collapsed. JSON iteration order never decides which value wins.
     */
    private fun dedupeCaseInsensitive(obj: JsonObject, path: String): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        val seen = HashMap<String, String>()
        for ((key, raw) in obj) {
            val value = dedupeCaseInsensitiveElement(raw, if (path.isEmpty()) key else "$path.$key")
            val lower = key.lowercase()
            val existingKey = seen[lower]
            if (existingKey == null) {
                seen[lower] = key
                out[key] = value
            } else if (out[existingKey] != value) {
                throw ScimException.badRequest(
                    ScimType.INVALID_SYNTAX,
                    "Keys '$existingKey' and '$key' differ only in case and have different values",
                )
            }
        }
        return JsonObject(out)
    }

    private fun dedupeCaseInsensitiveElement(value: JsonElement, path: String): JsonElement = when (value) {
        is JsonObject -> dedupeCaseInsensitive(value, path)
        is JsonArray -> JsonArray(value.map { dedupeCaseInsensitiveElement(it, path) })
        else -> value
    }

    private fun invalidValue(detail: String) = ScimException.badRequest(ScimType.INVALID_VALUE, detail)

    companion object {
        const val DEFAULT_MAX_MULTI_VALUED = 25_000

        /**
         * RFC 7644 §3.5.2: an operation that sets `primary: true` on a value sets it to false on every other value.
         * [newPrimaries] are the values the operation just made primary; if there are several, the request is invalid.
         */
        internal fun demoteOthers(items: List<JsonElement>, newPrimaries: Set<JsonElement>): List<JsonElement> {
            if (newPrimaries.isEmpty()) return items
            return items.map { item ->
                if (item !in newPrimaries && isPrimary(item)) {
                    val obj = item as JsonObject
                    val key = obj.keys.first { it.equals("primary", ignoreCase = true) }
                    JsonObject(LinkedHashMap(obj).apply { put(key, JsonPrimitive(false)) })
                } else {
                    item
                }
            }
        }

        /**
         * Multi-valued complex attributes whose `value` is immutable (Group `members`) are references: two values
         * with the same `value` are the same member, whatever `display` or `$ref` say.
         */
        internal fun isIdentityKeyed(definition: AttributeDefinition): Boolean =
            definition.multiValued && definition.isComplex &&
                definition.subAttribute("value")?.mutability == id.walt.scim.schema.Mutability.IMMUTABLE

        internal fun memberKey(item: JsonElement): String? =
            ((item as? JsonObject)?.let { obj -> obj.keys.firstOrNull { it.equals("value", ignoreCase = true) }?.let(obj::get) }
                as? JsonPrimitive)?.content

        internal fun isPrimary(item: JsonElement): Boolean {
            val obj = item as? JsonObject ?: return false
            val key = obj.keys.firstOrNull { it.equals("primary", ignoreCase = true) } ?: return false
            return (obj[key] as? JsonPrimitive)?.content == "true"
        }
    }
}
