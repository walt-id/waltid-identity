package id.walt.scim.schema

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Attribute data types, RFC 7643 §2.3. */
enum class AttributeType(val value: String) {
    STRING("string"),
    BOOLEAN("boolean"),
    DECIMAL("decimal"),
    INTEGER("integer"),
    DATE_TIME("dateTime"),
    BINARY("binary"),
    REFERENCE("reference"),
    COMPLEX("complex"),
}

/** RFC 7643 §7 `mutability`. */
enum class Mutability(val value: String) {
    READ_ONLY("readOnly"),
    READ_WRITE("readWrite"),
    IMMUTABLE("immutable"),
    WRITE_ONLY("writeOnly"),
}

/** RFC 7643 §7 `returned`. */
enum class Returned(val value: String) {
    ALWAYS("always"),
    NEVER("never"),
    DEFAULT("default"),
    REQUEST("request"),
}

/** RFC 7643 §7 `uniqueness`. */
enum class Uniqueness(val value: String) {
    NONE("none"),
    SERVER("server"),
    GLOBAL("global"),
}

/**
 * One attribute (or sub-attribute) of a schema, with the characteristics from RFC 7643 §7.
 * Defaults follow RFC 7643 §2.2.
 */
data class AttributeDefinition(
    val name: String,
    val type: AttributeType = AttributeType.STRING,
    val multiValued: Boolean = false,
    val required: Boolean = false,
    val caseExact: Boolean = false,
    val mutability: Mutability = Mutability.READ_WRITE,
    val returned: Returned = Returned.DEFAULT,
    val uniqueness: Uniqueness = Uniqueness.NONE,
    val canonicalValues: List<String> = emptyList(),
    val referenceTypes: List<String> = emptyList(),
    val subAttributes: List<AttributeDefinition> = emptyList(),
    val description: String = "",
) {
    init {
        require(name.isNotBlank()) { "Attribute name must not be blank" }
        require(type == AttributeType.COMPLEX || subAttributes.isEmpty()) {
            "Only complex attributes have sub-attributes ($name)"
        }
    }

    val isComplex: Boolean get() = type == AttributeType.COMPLEX

    /** Case-insensitive sub-attribute lookup. */
    fun subAttribute(name: String): AttributeDefinition? =
        subAttributes.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("type", type.value)
        put("multiValued", multiValued)
        put("description", description)
        put("required", required)
        if (type == AttributeType.STRING || type == AttributeType.REFERENCE || type == AttributeType.BINARY) {
            put("caseExact", caseExact)
        }
        if (canonicalValues.isNotEmpty()) put("canonicalValues", JsonArray(canonicalValues.map(::JsonPrimitive)))
        if (referenceTypes.isNotEmpty()) put("referenceTypes", JsonArray(referenceTypes.map(::JsonPrimitive)))
        put("mutability", mutability.value)
        put("returned", returned.value)
        if (type != AttributeType.COMPLEX && type != AttributeType.BOOLEAN) put("uniqueness", uniqueness.value)
        if (subAttributes.isNotEmpty()) put("subAttributes", JsonArray(subAttributes.map { it.toJson() }))
    }
}
