package id.walt.scim.schema

import id.walt.scim.schema.AttributeType.COMPLEX
import id.walt.scim.schema.AttributeType.DATE_TIME
import id.walt.scim.schema.AttributeType.REFERENCE
import id.walt.scim.schema.AttributeType.STRING

/**
 * Attributes every resource has (RFC 7643 §3.1). They are not part of any schema, so they are defined here and
 * resolved before the schemas are consulted.
 */
object CommonAttributes {
    const val ID = "id"
    const val EXTERNAL_ID = "externalId"
    const val META = "meta"
    const val SCHEMAS = "schemas"

    val id = AttributeDefinition(
        ID, STRING, caseExact = true, mutability = Mutability.READ_ONLY,
        returned = Returned.ALWAYS, uniqueness = Uniqueness.SERVER,
    )

    val externalId = AttributeDefinition(EXTERNAL_ID, STRING, caseExact = true)

    val meta = AttributeDefinition(
        META, COMPLEX, mutability = Mutability.READ_ONLY,
        subAttributes = listOf(
            AttributeDefinition("resourceType", STRING, caseExact = true, mutability = Mutability.READ_ONLY),
            AttributeDefinition("created", DATE_TIME, mutability = Mutability.READ_ONLY),
            AttributeDefinition("lastModified", DATE_TIME, mutability = Mutability.READ_ONLY),
            AttributeDefinition("location", REFERENCE, caseExact = true, mutability = Mutability.READ_ONLY),
            AttributeDefinition("version", STRING, caseExact = true, mutability = Mutability.READ_ONLY),
        ),
    )

    private val all = listOf(id, externalId, meta)

    fun find(name: String): AttributeDefinition? = all.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun isCommon(name: String): Boolean =
        find(name) != null || name.equals(SCHEMAS, ignoreCase = true)
}
