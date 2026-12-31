package id.walt.scim.schema

import id.walt.scim.ScimUrns
import id.walt.scim.schema.AttributeType.BOOLEAN
import id.walt.scim.schema.AttributeType.COMPLEX
import id.walt.scim.schema.AttributeType.REFERENCE
import id.walt.scim.schema.AttributeType.STRING

/**
 * The User and Group schemas from RFC 7643 §4 and the Enterprise User extension from RFC 7643 §4.3,
 * plus the default resource types that use them.
 */
object CoreSchemas {

    /** Sub-attributes shared by the standard multi-valued complex attributes (RFC 7643 §2.4). */
    private fun multiValuedSubAttributes(
        valueType: AttributeType = STRING,
        canonicalTypes: List<String> = emptyList(),
        valueMutability: Mutability = Mutability.READ_WRITE,
        valueRequired: Boolean = false,
    ) = listOf(
        AttributeDefinition("value", valueType, required = valueRequired, mutability = valueMutability),
        AttributeDefinition("display", STRING),
        AttributeDefinition("type", STRING, canonicalValues = canonicalTypes),
        AttributeDefinition("primary", BOOLEAN),
    )

    private fun multiValued(
        name: String,
        canonicalTypes: List<String> = emptyList(),
        valueType: AttributeType = STRING,
        description: String = "",
    ) = AttributeDefinition(
        name, COMPLEX, multiValued = true,
        subAttributes = multiValuedSubAttributes(valueType, canonicalTypes),
        description = description,
    )

    val USER: SchemaDefinition = SchemaDefinition(
        id = ScimUrns.CORE_USER,
        name = "User",
        description = "User Account",
        attributes = listOf(
            AttributeDefinition("userName", STRING, required = true, uniqueness = Uniqueness.SERVER,
                description = "Unique identifier for the User, typically used to authenticate to the service provider"),
            AttributeDefinition(
                "name", COMPLEX,
                subAttributes = listOf(
                    AttributeDefinition("formatted", STRING),
                    AttributeDefinition("familyName", STRING),
                    AttributeDefinition("givenName", STRING),
                    AttributeDefinition("middleName", STRING),
                    AttributeDefinition("honorificPrefix", STRING),
                    AttributeDefinition("honorificSuffix", STRING),
                ),
                description = "The components of the user's real name",
            ),
            AttributeDefinition("displayName", STRING),
            AttributeDefinition("nickName", STRING),
            AttributeDefinition("profileUrl", REFERENCE, referenceTypes = listOf("external")),
            AttributeDefinition("title", STRING),
            AttributeDefinition("userType", STRING),
            AttributeDefinition("preferredLanguage", STRING),
            AttributeDefinition("locale", STRING),
            AttributeDefinition("timezone", STRING),
            AttributeDefinition("active", BOOLEAN),
            AttributeDefinition("password", STRING, mutability = Mutability.WRITE_ONLY, returned = Returned.NEVER),
            multiValued("emails", listOf("work", "home", "other")),
            multiValued("phoneNumbers", listOf("work", "home", "mobile", "fax", "pager", "other")),
            multiValued("ims", listOf("aim", "gtalk", "icq", "xmpp", "msn", "skype", "qq", "yahoo")),
            multiValued("photos", listOf("photo", "thumbnail"), valueType = REFERENCE),
            AttributeDefinition(
                "addresses", COMPLEX, multiValued = true,
                subAttributes = listOf(
                    AttributeDefinition("formatted", STRING),
                    AttributeDefinition("streetAddress", STRING),
                    AttributeDefinition("locality", STRING),
                    AttributeDefinition("region", STRING),
                    AttributeDefinition("postalCode", STRING),
                    AttributeDefinition("country", STRING),
                    AttributeDefinition("type", STRING, canonicalValues = listOf("work", "home", "other")),
                    AttributeDefinition("primary", BOOLEAN),
                ),
            ),
            // Derived from Group membership by the service provider (RFC 7643 §4.1.2).
            AttributeDefinition(
                "groups", COMPLEX, multiValued = true, mutability = Mutability.READ_ONLY,
                subAttributes = listOf(
                    AttributeDefinition("value", STRING, mutability = Mutability.READ_ONLY),
                    AttributeDefinition("\$ref", REFERENCE, referenceTypes = listOf("User", "Group"),
                        mutability = Mutability.READ_ONLY),
                    AttributeDefinition("display", STRING, mutability = Mutability.READ_ONLY),
                    AttributeDefinition("type", STRING, canonicalValues = listOf("direct", "indirect"),
                        mutability = Mutability.READ_ONLY),
                ),
            ),
            multiValued("entitlements"),
            multiValued("roles"),
            multiValued("x509Certificates", valueType = AttributeType.BINARY),
        ),
    )

    val ENTERPRISE_USER: SchemaDefinition = SchemaDefinition(
        id = ScimUrns.ENTERPRISE_USER,
        name = "EnterpriseUser",
        description = "Enterprise User",
        attributes = listOf(
            AttributeDefinition("employeeNumber", STRING),
            AttributeDefinition("costCenter", STRING),
            AttributeDefinition("organization", STRING),
            AttributeDefinition("division", STRING),
            AttributeDefinition("department", STRING),
            AttributeDefinition(
                "manager", COMPLEX,
                subAttributes = listOf(
                    AttributeDefinition("value", STRING),
                    AttributeDefinition("\$ref", REFERENCE, referenceTypes = listOf("User")),
                    AttributeDefinition("displayName", STRING, mutability = Mutability.READ_ONLY),
                ),
            ),
        ),
    )

    val GROUP: SchemaDefinition = SchemaDefinition(
        id = ScimUrns.CORE_GROUP,
        name = "Group",
        description = "Group",
        attributes = listOf(
            AttributeDefinition("displayName", STRING, required = true),
            AttributeDefinition(
                "members", COMPLEX, multiValued = true,
                subAttributes = listOf(
                    AttributeDefinition("value", STRING, mutability = Mutability.IMMUTABLE),
                    AttributeDefinition("\$ref", REFERENCE, referenceTypes = listOf("User", "Group"),
                        mutability = Mutability.IMMUTABLE),
                    AttributeDefinition("display", STRING, mutability = Mutability.READ_ONLY),
                    AttributeDefinition("type", STRING, canonicalValues = listOf("User", "Group"),
                        mutability = Mutability.IMMUTABLE),
                ),
            ),
        ),
    )

    val USER_RESOURCE_TYPE: ResourceTypeDefinition = ResourceTypeDefinition(
        id = "User",
        endpoint = "/Users",
        description = "User Account",
        schemaUrn = ScimUrns.CORE_USER,
        extensions = listOf(SchemaExtension(ScimUrns.ENTERPRISE_USER, required = false)),
    )

    val GROUP_RESOURCE_TYPE: ResourceTypeDefinition = ResourceTypeDefinition(
        id = "Group",
        endpoint = "/Groups",
        description = "Group",
        schemaUrn = ScimUrns.CORE_GROUP,
    )
}
