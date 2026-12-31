package id.walt.scim.filter

import id.walt.scim.json.getIgnoreCase
import id.walt.scim.path.AttributePath
import id.walt.scim.schema.AttributeDefinition
import id.walt.scim.schema.AttributeType
import id.walt.scim.schema.ResourceTypeDefinition
import id.walt.scim.schema.ScimSchemaRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Evaluates a [Filter] against a stored JSON document in memory, following RFC 7644 §3.4.2.2:
 *
 * - String comparison honours the attribute's `caseExact`; unknown attributes compare case-insensitively.
 * - A multi-valued attribute matches if any of its values matches. For multi-valued complex attributes without a
 *   sub-attribute, the `value` sub-attribute is compared.
 * - `gt`, `ge`, `lt` and `le` work on strings, numbers and dateTime values (ISO 8601 strings compare correctly as
 *   text when they use the same offset); they never match booleans or null.
 * - `ne` matches when the attribute is absent.
 *
 * Used by the in-memory store and available to adapters that filter after loading.
 */
class FilterEvaluator(private val registry: ScimSchemaRegistry) {

    fun matches(type: ResourceTypeDefinition, document: JsonObject, filter: Filter): Boolean =
        eval(type, document, filter, null)

    /**
     * Evaluates a value filter, as in `emails[type eq "work"]`, against one value of a multi-valued attribute.
     * Paths in [filter] name sub-attributes of [definition]. A simple value is addressed as `value`.
     */
    fun matchesValue(
        type: ResourceTypeDefinition,
        definition: AttributeDefinition,
        value: JsonElement,
        filter: Filter,
    ): Boolean {
        val obj = value as? JsonObject ?: JsonObject(mapOf("value" to value))
        return eval(type, JsonObject(emptyMap()), filter, Scoped(obj, definition))
    }

    /** [scope] is set inside a value path: the complex value whose sub-attributes are being tested. */
    private fun eval(type: ResourceTypeDefinition, doc: JsonObject, filter: Filter, scope: Scoped?): Boolean =
        when (filter) {
            is Filter.And -> eval(type, doc, filter.left, scope) && eval(type, doc, filter.right, scope)
            is Filter.Or -> eval(type, doc, filter.left, scope) || eval(type, doc, filter.right, scope)
            is Filter.Not -> !eval(type, doc, filter.filter, scope)
            is Filter.Present -> {
                val target = values(type, doc, filter.path, scope)
                (if (filter.path.subAttribute == null) target.rawValues else target.values).any { isPresent(it) }
            }
            is Filter.Compare -> {
                val target = values(type, doc, filter.path, scope)
                if (target.values.isEmpty()) {
                    filter.op == CompareOp.NE && filter.value != JsonNull
                } else if (filter.op == CompareOp.NE) {
                    target.values.none { compare(it, CompareOp.EQ, filter.value, target.caseExact, target.type) }
                } else {
                    target.values.any { compare(it, filter.op, filter.value, target.caseExact, target.type) }
                }
            }
            is Filter.ValuePath -> {
                val attribute = values(type, doc, filter.attribute, scope)
                val definition = attribute.definition
                attribute.rawValues.any { item ->
                    val obj = item as? JsonObject ?: return@any false
                    eval(type, doc, filter.filter, Scoped(obj, definition))
                }
            }
        }

    private class Scoped(val value: JsonObject, val definition: AttributeDefinition?)

    private class Target(
        val values: List<JsonElement>,
        val rawValues: List<JsonElement>,
        val caseExact: Boolean,
        val type: AttributeType?,
        val definition: AttributeDefinition?,
    )

    private fun values(type: ResourceTypeDefinition, doc: JsonObject, path: AttributePath, scope: Scoped?): Target {
        if (scope != null) {
            // Inside a value path, the path names a sub-attribute of the scoped complex value.
            val sub = scope.definition?.subAttribute(path.name)
            val value = scope.value.getIgnoreCase(path.name)
            val list = flatten(value)
            return Target(list, list, sub?.caseExact ?: false, sub?.type, sub)
        }

        val resolved = registry.resolve(type, path)
        val container = when {
            resolved == null -> {
                val urn = path.schemaUrn
                if (urn == null || urn.equals(type.schemaUrn, ignoreCase = true)) doc else doc.getIgnoreCase(urn) as? JsonObject
            }
            else -> resolved.extensionUrn(type)?.let { doc.getIgnoreCase(it) as? JsonObject } ?: doc
        } ?: return Target(emptyList(), emptyList(), false, null, null)

        val top = container.getIgnoreCase(path.name)
        val attribute = resolved?.attribute
        val raw = flatten(top)

        val subName = path.subAttribute
            ?: if (attribute != null && attribute.multiValued && attribute.isComplex) "value" else null
        if (subName == null) {
            return Target(raw, raw, attribute?.caseExact ?: false, attribute?.type, attribute)
        }
        val sub = attribute?.subAttribute(subName)
        val values = raw.flatMap { item -> flatten((item as? JsonObject)?.getIgnoreCase(subName)) }
        return Target(values, raw, sub?.caseExact ?: false, sub?.type, attribute)
    }

    private fun flatten(value: JsonElement?): List<JsonElement> = when (value) {
        null, JsonNull -> emptyList()
        is JsonArray -> value.filter { it != JsonNull }
        else -> listOf(value)
    }

    private fun isPresent(value: JsonElement): Boolean = when (value) {
        JsonNull -> false
        is JsonPrimitive -> !value.isString || value.content.isNotEmpty()
        is JsonArray -> value.isNotEmpty()
        is JsonObject -> value.isNotEmpty()
    }

    private fun compare(
        actual: JsonElement,
        op: CompareOp,
        expected: JsonPrimitive,
        caseExact: Boolean,
        type: AttributeType?,
    ): Boolean {
        val a = actual as? JsonPrimitive ?: return false
        if (expected == JsonNull) return false
        if (a == JsonNull) return false

        // Booleans support only equality.
        if (!a.isString && a.content.toBooleanStrictOrNull() != null) {
            val expectedBool = if (expected.isString) null else expected.content.toBooleanStrictOrNull()
            return op == CompareOp.EQ && expectedBool != null && expectedBool == a.content.toBooleanStrictOrNull()
        }

        // Numbers compare numerically.
        if (!a.isString) {
            val x = a.content.toDoubleOrNull() ?: return false
            val y = if (expected.isString) return false else expected.content.toDoubleOrNull() ?: return false
            return when (op) {
                CompareOp.EQ -> x == y
                CompareOp.NE -> x != y
                CompareOp.GT -> x > y
                CompareOp.GE -> x >= y
                CompareOp.LT -> x < y
                CompareOp.LE -> x <= y
                CompareOp.CO, CompareOp.SW, CompareOp.EW -> false
            }
        }

        if (!expected.isString) return false
        val ignoreCase = !caseExact && type != AttributeType.BINARY
        val x = a.content
        val y = expected.content
        return when (op) {
            CompareOp.EQ -> x.equals(y, ignoreCase)
            CompareOp.NE -> !x.equals(y, ignoreCase)
            CompareOp.CO -> x.contains(y, ignoreCase)
            CompareOp.SW -> x.startsWith(y, ignoreCase)
            CompareOp.EW -> x.endsWith(y, ignoreCase)
            CompareOp.GT -> order(x, y, ignoreCase) > 0
            CompareOp.GE -> order(x, y, ignoreCase) >= 0
            CompareOp.LT -> order(x, y, ignoreCase) < 0
            CompareOp.LE -> order(x, y, ignoreCase) <= 0
        }
    }

    private fun order(x: String, y: String, ignoreCase: Boolean): Int = x.compareTo(y, ignoreCase)
}
