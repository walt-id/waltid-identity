package id.walt.scim.patch

import id.walt.scim.ScimUrns
import id.walt.scim.compat.CompatProfile
import id.walt.scim.document.DocumentParser
import id.walt.scim.document.UnknownAttributePolicy
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.filter.CompareOp
import id.walt.scim.filter.Filter
import id.walt.scim.filter.FilterEvaluator
import id.walt.scim.filter.FilterParser
import id.walt.scim.json.getIgnoreCase
import id.walt.scim.json.isUnassigned
import id.walt.scim.json.keyIgnoreCase
import id.walt.scim.json.withIgnoreCase
import id.walt.scim.json.withoutIgnoreCase
import id.walt.scim.path.AttributePath
import id.walt.scim.schema.AttributeDefinition
import id.walt.scim.schema.CommonAttributes
import id.walt.scim.schema.Mutability
import id.walt.scim.schema.ResourceTypeDefinition
import id.walt.scim.schema.ScimSchemaRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Applies PATCH operations to a stored document, in order, on a copy (RFC 7644 §3.5.2, design §4.2). The caller writes
 * the result only if every operation succeeded, which makes the request atomic.
 *
 * Covered:
 * - path-less `add` and `replace`, including extension containers (rejected only under the interop profile);
 * - attribute, sub-attribute and URN-qualified paths;
 * - value filters (`emails[type eq "work"]`, `emails[type eq "work"].value`) for add, replace and remove;
 * - `primary` exclusivity, `mutability`, required attributes, implicit `schemas` for extensions;
 * - the lenient vendor variants of design §9.2: filtered-path upsert, remove with a value list, dotted and URN keys in
 *   a path-less value, manager shapes, string booleans, `""` clearing under the Entra profile, and `id` echoed in a
 *   path-less value.
 */
class PatchApplier(
    private val registry: ScimSchemaRegistry,
    private val profile: CompatProfile,
    /** The request parser for [profile]; used for the values the client sends. */
    private val parser: DocumentParser,
    private val maxMultiValued: Int = DocumentParser.DEFAULT_MAX_MULTI_VALUED,
) {
    private val evaluator = FilterEvaluator(registry)
    private val filterParser = FilterParser(registry.schemaUrns)
    private val unknownAttributes: UnknownAttributePolicy get() = profile.unknownAttributes

    /**
     * Applies [operations] to [stored]. [resourceId] is the id from the URL; a path-less value may echo it in lenient
     * mode (Okta's group rename).
     */
    fun apply(
        type: ResourceTypeDefinition,
        stored: JsonObject,
        operations: List<PatchOperation>,
        resourceId: String? = null,
    ): JsonObject = operations.fold(stored) { json, operation -> applyOne(type, json, operation, resourceId) }

    fun parsePath(raw: String): PatchPath = PatchPath.parse(raw, registry.schemaUrns, filterParser)

    private fun applyOne(
        type: ResourceTypeDefinition,
        json: JsonObject,
        operation: PatchOperation,
        resourceId: String?,
    ): JsonObject {
        val rawPath = operation.path
        if (rawPath == null) {
            if (operation.op == PatchOperation.Op.REMOVE) {
                throw ScimException.badRequest(ScimType.NO_TARGET, "A remove operation needs a path")
            }
            if (profile.interop) {
                throw ScimException.badRequest(ScimType.INVALID_PATH, "The interop profile requires a path on every operation")
            }
            val value = operation.value as? JsonObject
                ?: throw ScimException.badRequest(ScimType.INVALID_VALUE, "A ${operation.op.value} without path needs an object value")
            return applyPathless(type, json, operation.op, value, resourceId)
        }
        return applyAtPath(type, json, operation.op, parsePath(rawPath), operation.value)
    }

    private fun applyPathless(
        type: ResourceTypeDefinition,
        json: JsonObject,
        op: PatchOperation.Op,
        value: JsonObject,
        resourceId: String?,
    ): JsonObject {
        var result = json
        for ((key, attributeValue) in value) {
            val extension = type.extensions.firstOrNull { it.schemaUrn.equals(key, ignoreCase = true) }
            when {
                key.equals(CommonAttributes.SCHEMAS, ignoreCase = true) -> Unit
                key.equals(CommonAttributes.ID, ignoreCase = true) -> {
                    // Okta echoes the id in a path-less group rename (design §9.2 row 7).
                    val same = resourceId != null && (attributeValue as? JsonPrimitive)?.content == resourceId
                    if (!(profile.lenient && same)) {
                        throw ScimException.badRequest(ScimType.MUTABILITY, "id is read-only")
                    }
                }
                key.equals(CommonAttributes.META, ignoreCase = true) -> if (!profile.lenient) {
                    throw ScimException.badRequest(ScimType.MUTABILITY, "meta is read-only")
                }
                extension != null -> {
                    val container = attributeValue as? JsonObject
                    if (container == null) {
                        if (attributeValue.isUnassigned() && op == PatchOperation.Op.REPLACE) continue
                        throw ScimException.badRequest(ScimType.INVALID_VALUE, "Extension ${extension.schemaUrn} must be an object")
                    }
                    for ((innerKey, innerValue) in container) {
                        val path = if ('.' in innerKey && profile.lenient) {
                            parsePath("${extension.schemaUrn}:$innerKey")
                        } else {
                            pathOf(AttributePath(extension.schemaUrn, innerKey))
                        }
                        result = applyAtPath(type, result, op, path, innerValue)
                    }
                }
                '.' in key || key.startsWith("urn:", ignoreCase = true) -> {
                    // Entra's aadOptscim062020 job sends dotted and fully qualified keys (design §9.2 row 5).
                    if (!profile.lenient) {
                        throw ScimException.badRequest(
                            ScimType.INVALID_SYNTAX,
                            "Keys of a path-less value must be attribute names, not paths: $key",
                        )
                    }
                    result = applyAtPath(type, result, op, parsePath(key), attributeValue)
                }
                else -> result = applyAtPath(type, result, op, pathOf(AttributePath(null, key)), attributeValue)
            }
        }
        return result
    }

    private fun pathOf(path: AttributePath) = PatchPath(path.parent, null, path.subAttribute)

    private fun applyAtPath(
        type: ResourceTypeDefinition,
        json: JsonObject,
        requestedOp: PatchOperation.Op,
        requestedPath: PatchPath,
        requestedValue: JsonElement?,
    ): JsonObject {
        val (op, path, value) = normalizeManager(type, requestedOp, requestedPath, requestedValue)

        if (path.attribute.schemaUrn == null && path.attribute.name.equals(CommonAttributes.SCHEMAS, ignoreCase = true)) {
            throw ScimException.badRequest(ScimType.INVALID_PATH, "\"schemas\" cannot be patched directly")
        }
        val resolved = registry.resolve(type, path.attribute)
        val extensionUrn = resolved?.extensionUrn(type) ?: path.attribute.schemaUrn?.takeUnless {
            it.equals(type.schemaUrn, ignoreCase = true)
        }
        val container = if (extensionUrn == null) json
        else json.getIgnoreCase(extensionUrn) as? JsonObject ?: JsonObject(emptyMap())

        val updatedContainer = if (resolved == null) {
            applyUnknown(container, op, path, value) ?: return json
        } else {
            val attribute = resolved.attribute
            if (attribute.mutability == Mutability.READ_ONLY) {
                throw ScimException.badRequest(ScimType.MUTABILITY, "${attribute.name} is read-only")
            }
            val sub = path.subAttribute?.let {
                attribute.subAttribute(it)
                    ?: throw ScimException.badRequest(ScimType.INVALID_PATH, "Unknown sub-attribute: $path")
            }
            val attributePath = AttributePath(extensionUrn, attribute.name, sub?.name)
            val clearing = op != PatchOperation.Op.REMOVE && isClearValue(attributePath, value)
            when {
                path.filter != null -> {
                    if (!attribute.multiValued) {
                        throw ScimException.badRequest(ScimType.INVALID_PATH, "A value filter needs a multi-valued attribute: $path")
                    }
                    applyFiltered(type, container, op, attribute, path.filter, sub, if (clearing) null else value, clearing)
                }
                sub != null && attribute.multiValued ->
                    applyToSubOfAll(container, op, attribute, sub, if (clearing) null else value, clearing)
                sub != null -> {
                    val current = container.getIgnoreCase(attribute.name) as? JsonObject
                    checkMutability(sub, attribute, current?.getIgnoreCase(sub.name), op, clearing)
                    applyToSubAttribute(container, if (clearing) PatchOperation.Op.REMOVE else op, attribute, sub, value, attributePath)
                }
                else -> {
                    checkMutability(attribute, null, container.getIgnoreCase(attribute.name), op, clearing)
                    applyToAttribute(container, if (clearing) PatchOperation.Op.REMOVE else op, attribute, value, attributePath)
                }
            }
        }

        return if (extensionUrn == null) {
            updatedContainer
        } else {
            val canonicalUrn = registry.schema(extensionUrn)?.id ?: extensionUrn
            if (updatedContainer.isEmpty()) {
                removeSchema(json.withoutIgnoreCase(canonicalUrn), canonicalUrn)
            } else {
                addSchema(json.withIgnoreCase(canonicalUrn, updatedContainer), canonicalUrn)
            }
        }
    }

    /** `null` always unassigns; `""` unassigns only where the connection's profile says so (design §9.2 row 10). */
    private fun isClearValue(path: AttributePath, value: JsonElement?): Boolean = when {
        value == null || value == JsonNull -> true
        value is JsonPrimitive && value.isString && value.content.isEmpty() -> profile.clearsOnEmptyString(path)
        else -> false
    }

    // ------------------------------------------------------------------ whole attribute

    private fun applyToAttribute(
        container: JsonObject,
        op: PatchOperation.Op,
        attribute: AttributeDefinition,
        value: JsonElement?,
        path: AttributePath,
    ): JsonObject {
        val current = container.getIgnoreCase(attribute.name)
        if (op == PatchOperation.Op.REMOVE) {
            if (attribute.multiValued && value != null && value != JsonNull) {
                return removeListedValues(container, attribute, current as? JsonArray, value, path)
            }
            if (attribute.required) {
                throw ScimException.badRequest(ScimType.MUTABILITY, "${attribute.name} is required and cannot be removed")
            }
            return container.withoutIgnoreCase(attribute.name)
        }

        val newValue: JsonElement? = when {
            attribute.multiValued -> {
                val asArray = when (value) {
                    is JsonArray -> value
                    // A single value for a multi-valued attribute is a common client shortcut.
                    else -> if (profile.lenient) JsonArray(listOf(value!!)) else value!!
                }
                val parsed = (parser.parseValue(attribute, stripReadOnlySubs(attribute, asArray), path.toString()) as? JsonArray)
                    .orEmpty()
                val additive = op == PatchOperation.Op.ADD ||
                    (profile.entraReplaceMembersAsAdditive && DocumentParser.isIdentityKeyed(attribute))
                val merged = if (additive) {
                    val existing = (current as? JsonArray).orEmpty()
                    val fresh = parsed.filter { candidate -> existing.none { sameValue(attribute, it, candidate) } }
                    DocumentParser.demoteOthers(existing + fresh, fresh.filter { DocumentParser.isPrimary(it) }.toSet())
                } else {
                    parsed
                }
                checkSize(attribute, merged.size)
                if (merged.isEmpty()) null else JsonArray(merged)
            }
            attribute.isComplex -> {
                val parsed = parser.parseValue(attribute, stripReadOnlySubs(attribute, value!!), path.toString()) as? JsonObject
                val existing = current as? JsonObject
                when {
                    parsed == null -> existing
                    existing == null -> parsed
                    // The interop profile replaces complex attributes wholesale; the RFC merges sub-attributes.
                    profile.interop && op == PatchOperation.Op.REPLACE -> parsed
                    else -> merge(existing, parsed)
                }
            }
            else -> parser.parseValue(attribute, value!!, path.toString())
        }

        return if (newValue.isUnassigned()) {
            if (attribute.required) {
                throw ScimException.badRequest(ScimType.MUTABILITY, "${attribute.name} is required and cannot be removed")
            }
            container.withoutIgnoreCase(attribute.name)
        } else {
            container.withIgnoreCase(attribute.name, newValue!!)
        }
    }

    /**
     * `remove` with a value list on a multi-valued attribute (Entra's default job, design §9.2 row 3): removes exactly
     * the listed values and never wipes the attribute. Not RFC 7644, so RFC and interop-profile modes reject it.
     */
    private fun removeListedValues(
        container: JsonObject,
        attribute: AttributeDefinition,
        current: JsonArray?,
        value: JsonElement,
        path: AttributePath,
    ): JsonObject {
        if (!profile.lenient) {
            throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "A remove operation must not carry a value: $path")
        }
        val listed: List<JsonElement> = when (value) {
            is JsonArray -> value
            // UnboundID also accepts the {"members": [...]} wrapper.
            is JsonObject -> (value.getIgnoreCase(attribute.name) as? JsonArray) ?: listOf(value)
            else -> listOf(value)
        }
        val existing = current.orEmpty()
        val remaining = existing.filter { item -> listed.none { target -> matchesListed(item, target) } }
        if (remaining.size == existing.size) return container
        return if (remaining.isEmpty()) container.withoutIgnoreCase(attribute.name)
        else container.withIgnoreCase(attribute.name, JsonArray(remaining))
    }

    private fun matchesListed(item: JsonElement, target: JsonElement): Boolean {
        val targetKey = DocumentParser.memberKey(target)
        return if (targetKey != null) DocumentParser.memberKey(item) == targetKey else item == target
    }

    // ------------------------------------------------------------------ value filters

    private fun applyFiltered(
        type: ResourceTypeDefinition,
        container: JsonObject,
        op: PatchOperation.Op,
        attribute: AttributeDefinition,
        filter: Filter,
        sub: AttributeDefinition?,
        value: JsonElement?,
        clearing: Boolean,
    ): JsonObject {
        val current = (container.getIgnoreCase(attribute.name) as? JsonArray).orEmpty()
        val matched = current.indices.filter { evaluator.matchesValue(type, attribute, current[it], filter) }.toSet()
        val path = AttributePath(null, attribute.name, sub?.name).toString()

        if (op == PatchOperation.Op.REMOVE || clearing) {
            // A remove whose filter matches nothing succeeds without a change (RFC 7644 §3.5.2.2).
            if (matched.isEmpty()) return container
            val updated = if (sub == null) {
                current.filterIndexed { index, _ -> index !in matched }
            } else {
                matched.forEach { checkMutability(sub, attribute, (current[it] as? JsonObject)?.getIgnoreCase(sub.name), op, true) }
                current.mapIndexedNotNull { index, item ->
                    if (index !in matched) item
                    else (item as? JsonObject)?.withoutIgnoreCase(sub.name)?.takeIf { it.isNotEmpty() }
                }
            }
            return withArray(container, attribute, updated)
        }

        if (matched.isEmpty()) {
            // Upsert (design §4.2, §9.2 row 8): lenient only, and only for eq filters.
            val seed = eqSeed(filter)
            if (!profile.lenient || seed == null) {
                throw ScimException.badRequest(ScimType.NO_TARGET, "No value of ${attribute.name} matches the filter")
            }
            val element = if (sub != null) {
                JsonObject(LinkedHashMap(seed).apply { put(sub.name, value!!) })
            } else {
                merge(JsonObject(seed), value as? JsonObject
                    ?: throw ScimException.badRequest(ScimType.INVALID_VALUE, "The value for $path must be an object"))
            }
            val parsed = (parser.parseValue(attribute, JsonArray(listOf(stripReadOnlySubs(attribute, element))), path) as? JsonArray)
                .orEmpty()
            val merged = DocumentParser.demoteOthers(current + parsed, parsed.filter { DocumentParser.isPrimary(it) }.toSet())
            checkSize(attribute, merged.size)
            return withArray(container, attribute, merged)
        }

        if (sub != null && matched.size > 1) {
            throw ScimException.badRequest(ScimType.NO_TARGET, "The filter matches more than one value of ${attribute.name}")
        }

        val newPrimaries = HashSet<JsonElement>()
        val updated = current.mapIndexed { index, item ->
            if (index !in matched) return@mapIndexed item
            val obj = item as? JsonObject ?: JsonObject(mapOf("value" to item))
            val next = if (sub != null) {
                checkMutability(sub, attribute, obj.getIgnoreCase(sub.name), op, false)
                val parsed = parser.parseValue(attribute, JsonArray(listOf(JsonObject(mapOf(sub.name to value!!)))), path) as? JsonArray
                val newSub = (parsed?.firstOrNull() as? JsonObject)?.get(sub.name)
                if (newSub == null) obj.withoutIgnoreCase(sub.name) else obj.withIgnoreCase(sub.name, newSub)
            } else {
                attribute.subAttributes.filter { it.mutability == Mutability.IMMUTABLE }.forEach {
                    checkMutability(it, attribute, obj.getIgnoreCase(it.name), PatchOperation.Op.REPLACE, false)
                }
                val parsed = (parser.parseValue(attribute, JsonArray(listOf(stripReadOnlySubs(attribute, value!!))), path) as? JsonArray)
                    ?.firstOrNull() as? JsonObject ?: JsonObject(emptyMap())
                if (op == PatchOperation.Op.REPLACE) parsed else merge(obj, parsed)
            }
            if (DocumentParser.isPrimary(next) && !DocumentParser.isPrimary(item)) newPrimaries += next
            next
        }
        return withArray(container, attribute, DocumentParser.demoteOthers(updated, newPrimaries))
    }

    /** `emails.type` on a multi-valued attribute without a filter addresses that sub-attribute of every value. */
    private fun applyToSubOfAll(
        container: JsonObject,
        op: PatchOperation.Op,
        attribute: AttributeDefinition,
        sub: AttributeDefinition,
        value: JsonElement?,
        clearing: Boolean,
    ): JsonObject {
        val current = (container.getIgnoreCase(attribute.name) as? JsonArray).orEmpty()
        val path = "${attribute.name}.${sub.name}"
        if (current.isEmpty()) {
            if (op == PatchOperation.Op.REMOVE || clearing) return container
            throw ScimException.badRequest(ScimType.NO_TARGET, "$path has no values to change")
        }
        current.forEach { checkMutability(sub, attribute, (it as? JsonObject)?.getIgnoreCase(sub.name), op, clearing) }
        val updated = current.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull item
            if (op == PatchOperation.Op.REMOVE || clearing) {
                obj.withoutIgnoreCase(sub.name).takeIf { it.isNotEmpty() }
            } else {
                val parsed = parser.parseValue(attribute, JsonArray(listOf(JsonObject(mapOf(sub.name to value!!)))), path) as? JsonArray
                (parsed?.firstOrNull() as? JsonObject)?.get(sub.name)?.let { obj.withIgnoreCase(sub.name, it) } ?: obj
            }
        }
        if (updated.count { DocumentParser.isPrimary(it) } > 1) {
            throw ScimException.badRequest(ScimType.INVALID_VALUE, "${attribute.name} would have more than one primary value")
        }
        return withArray(container, attribute, updated)
    }

    /** The sub-attribute values an eq-only filter pins down, to seed an upserted value; null otherwise. */
    private fun eqSeed(filter: Filter): Map<String, JsonElement>? = when (filter) {
        is Filter.Compare -> if (filter.op == CompareOp.EQ && filter.path.schemaUrn == null && filter.path.subAttribute == null) {
            mapOf(filter.path.name to filter.value)
        } else null
        is Filter.And -> {
            val left = eqSeed(filter.left)
            val right = eqSeed(filter.right)
            if (left != null && right != null) left + right else null
        }
        else -> null
    }

    // ------------------------------------------------------------------ singular complex sub-attributes

    private fun applyToSubAttribute(
        container: JsonObject,
        op: PatchOperation.Op,
        attribute: AttributeDefinition,
        sub: AttributeDefinition,
        value: JsonElement?,
        path: AttributePath,
    ): JsonObject {
        val current = container.getIgnoreCase(attribute.name) as? JsonObject ?: JsonObject(emptyMap())
        val updated = if (op == PatchOperation.Op.REMOVE || value.isUnassigned()) {
            current.withoutIgnoreCase(sub.name)
        } else {
            val parsed = parser.parseValue(attribute, JsonObject(mapOf(sub.name to value!!)), path.toString()) as? JsonObject
            val newSub = parsed?.get(sub.name)
            if (newSub == null) current.withoutIgnoreCase(sub.name) else current.withIgnoreCase(sub.name, newSub)
        }
        return if (updated.isEmpty()) container.withoutIgnoreCase(attribute.name)
        else container.withIgnoreCase(attribute.name, updated)
    }

    // ------------------------------------------------------------------ unknown attributes

    /** Unknown attributes follow the unknown-attribute policy. Returns null to leave the document unchanged. */
    private fun applyUnknown(
        container: JsonObject,
        op: PatchOperation.Op,
        path: PatchPath,
        value: JsonElement?,
    ): JsonObject? = when (unknownAttributes) {
        UnknownAttributePolicy.REJECT ->
            throw ScimException.badRequest(ScimType.INVALID_PATH, "Unknown attribute: $path")
        UnknownAttributePolicy.DROP -> null
        UnknownAttributePolicy.PRESERVE_OPAQUE -> when {
            path.subAttribute != null || path.filter != null ->
                throw ScimException.badRequest(ScimType.INVALID_PATH, "Only whole unknown attributes can be patched: $path")
            op == PatchOperation.Op.REMOVE || value.isUnassigned() -> container.withoutIgnoreCase(path.attribute.name)
            else -> container.withIgnoreCase(path.attribute.name, value!!)
        }
    }

    // ------------------------------------------------------------------ vendor shapes

    /**
     * Manager shapes (design §9.2 row 9). Entra sends `path: "manager"` with `[{"value": id}]`, a bare id, an object, or
     * `""` to clear. Lenient mode maps them all to the Enterprise User `manager.value`. RFC mode only accepts
     * `…:User:manager[.value]` with the RFC shape.
     */
    private fun normalizeManager(
        type: ResourceTypeDefinition,
        op: PatchOperation.Op,
        path: PatchPath,
        value: JsonElement?,
    ): Triple<PatchOperation.Op, PatchPath, JsonElement?> {
        val unchanged = Triple(op, path, value)
        if (!profile.lenient || !type.hasExtension(ScimUrns.ENTERPRISE_USER) || path.filter != null) return unchanged
        val attribute = path.attribute
        val inEnterprise = attribute.schemaUrn.equals(ScimUrns.ENTERPRISE_USER, ignoreCase = true)
        if (!attribute.name.equals("manager", ignoreCase = true) || !(attribute.schemaUrn == null || inEnterprise)) {
            return unchanged
        }
        val manager = PatchPath(AttributePath(ScimUrns.ENTERPRISE_USER, "manager"))
        val clear = Triple(PatchOperation.Op.REMOVE, manager, null)
        if (op == PatchOperation.Op.REMOVE) return Triple(op, if (path.subAttribute == null) manager else path.copy(attribute = manager.attribute), null)

        if (path.subAttribute != null) {
            if (!path.subAttribute.equals("value", ignoreCase = true)) return Triple(op, path.copy(attribute = manager.attribute), value)
            return if (value.isUnassigned() || (value as? JsonPrimitive)?.content?.isEmpty() == true) clear
            else Triple(op, path.copy(attribute = manager.attribute), value)
        }
        val obj: JsonObject? = when (value) {
            null, JsonNull -> null
            is JsonArray -> value.firstOrNull() as? JsonObject
            is JsonObject -> value
            is JsonPrimitive -> if (value.content.isEmpty()) null else JsonObject(mapOf("value" to JsonPrimitive(value.content)))
        }
        val id = obj?.getIgnoreCase("value") as? JsonPrimitive
        if (obj == null || id == null || id == JsonNull || id.content.isEmpty()) return clear
        return Triple(op, manager, obj)
    }

    // ------------------------------------------------------------------ helpers

    /**
     * RFC 7643 §7: readOnly can never be changed; immutable can be set once, when unassigned. [current] is the
     * attribute's current value, or the sub-attribute's when [parent] is set.
     */
    private fun checkMutability(
        definition: AttributeDefinition,
        parent: AttributeDefinition?,
        current: JsonElement?,
        op: PatchOperation.Op,
        clearing: Boolean,
    ) {
        val name = if (parent != null) "${parent.name}.${definition.name}" else definition.name
        when (definition.mutability) {
            Mutability.READ_ONLY -> throw ScimException.badRequest(ScimType.MUTABILITY, "$name is read-only")
            Mutability.IMMUTABLE -> if (!current.isUnassigned() &&
                (op == PatchOperation.Op.REMOVE || op == PatchOperation.Op.REPLACE || clearing)
            ) {
                throw ScimException.badRequest(ScimType.MUTABILITY, "$name is immutable and already set")
            }
            else -> Unit
        }
    }

    /** readOnly sub-attributes inside a value (Entra's member `display`) are accepted and ignored (design §9.2 row 4). */
    private fun stripReadOnlySubs(attribute: AttributeDefinition, value: JsonElement): JsonElement {
        if (!attribute.isComplex) return value
        fun strip(obj: JsonObject) = JsonObject(obj.filterKeys { key ->
            attribute.subAttribute(key)?.mutability != Mutability.READ_ONLY
        })
        return when (value) {
            is JsonObject -> strip(value)
            is JsonArray -> JsonArray(value.map { if (it is JsonObject) strip(it) else it })
            else -> value
        }
    }

    private fun sameValue(attribute: AttributeDefinition, a: JsonElement, b: JsonElement): Boolean =
        if (DocumentParser.isIdentityKeyed(attribute)) DocumentParser.memberKey(a) == DocumentParser.memberKey(b) else a == b

    private fun checkSize(attribute: AttributeDefinition, size: Int) {
        if (size > maxMultiValued) {
            throw ScimException.badRequest(ScimType.INVALID_VALUE, "${attribute.name} would have more than $maxMultiValued values")
        }
    }

    private fun merge(existing: JsonObject, update: JsonObject): JsonObject =
        JsonObject(LinkedHashMap(existing).apply {
            for ((k, v) in update) {
                existing.keyIgnoreCase(k)?.let { remove(it) }
                put(k, v)
            }
        })

    private fun withArray(container: JsonObject, attribute: AttributeDefinition, items: List<JsonElement>): JsonObject =
        if (items.isEmpty()) container.withoutIgnoreCase(attribute.name)
        else container.withIgnoreCase(attribute.name, JsonArray(items))

    private fun addSchema(json: JsonObject, urn: String): JsonObject {
        val schemas = (json[CommonAttributes.SCHEMAS] as? JsonArray).orEmpty()
        if (schemas.any { (it as? JsonPrimitive)?.content.equals(urn, ignoreCase = true) }) return json
        return json.withIgnoreCase(CommonAttributes.SCHEMAS, JsonArray(schemas + JsonPrimitive(urn)))
    }

    private fun removeSchema(json: JsonObject, urn: String): JsonObject {
        val schemas = (json[CommonAttributes.SCHEMAS] as? JsonArray) ?: return json
        return json.withIgnoreCase(
            CommonAttributes.SCHEMAS,
            JsonArray(schemas.filterNot { (it as? JsonPrimitive)?.content.equals(urn, ignoreCase = true) }),
        )
    }
}
