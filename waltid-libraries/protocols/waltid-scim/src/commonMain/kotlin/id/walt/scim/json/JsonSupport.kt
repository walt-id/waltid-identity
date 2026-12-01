package id.walt.scim.json

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Case-insensitive key lookup. SCIM attribute names and schema URNs ignore case (RFC 7643 §2.1). */
internal fun JsonObject.keyIgnoreCase(name: String): String? =
    if (containsKey(name)) name else keys.firstOrNull { it.equals(name, ignoreCase = true) }

internal fun JsonObject.getIgnoreCase(name: String): JsonElement? = keyIgnoreCase(name)?.let { this[it] }

/** A copy with [name] set, replacing any key that differs from it only in case. */
internal fun JsonObject.withIgnoreCase(name: String, value: JsonElement): JsonObject {
    val result = LinkedHashMap<String, JsonElement>(this)
    keyIgnoreCase(name)?.let { result.remove(it) }
    result[name] = value
    return JsonObject(result)
}

/** A copy without [name], matched case-insensitively. */
internal fun JsonObject.withoutIgnoreCase(name: String): JsonObject {
    val key = keyIgnoreCase(name) ?: return this
    return JsonObject(LinkedHashMap(this).apply { remove(key) })
}

/** RFC 7643 §2.5: null, an empty array and an absent attribute all mean "unassigned". */
internal fun JsonElement?.isUnassigned(): Boolean = when (this) {
    null, JsonNull -> true
    is JsonArray -> isEmpty()
    else -> false
}

internal val JsonElement.primitiveOrNull: JsonPrimitive? get() = this as? JsonPrimitive

internal fun JsonPrimitive.isStringValue(): Boolean = isString

internal fun JsonPrimitive.isBooleanValue(): Boolean = !isString && (content == "true" || content == "false")

internal fun JsonPrimitive.isNumberValue(): Boolean = !isString && this != JsonNull && content.toDoubleOrNull() != null
