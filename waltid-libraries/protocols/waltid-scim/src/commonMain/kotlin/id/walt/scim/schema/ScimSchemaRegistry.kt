package id.walt.scim.schema

import id.walt.scim.path.AttributePath

/**
 * The single source of schema knowledge. It drives validation, `mutability` and `returned` handling,
 * and the discovery endpoints, so all of them agree.
 *
 * Schema URNs and resource type ids are matched case-insensitively.
 */
class ScimSchemaRegistry private constructor(
    private val schemasByUrn: Map<String, SchemaDefinition>,
    private val resourceTypesById: Map<String, ResourceTypeDefinition>,
) {
    val schemas: List<SchemaDefinition> get() = schemasByUrn.values.toList()
    val resourceTypes: List<ResourceTypeDefinition> get() = resourceTypesById.values.toList()

    /** Every registered schema URN, in its canonical spelling. */
    val schemaUrns: Set<String> get() = schemasByUrn.values.map { it.id }.toSet()

    fun schema(urn: String): SchemaDefinition? = schemasByUrn[urn.lowercase()]

    fun resourceType(id: String): ResourceTypeDefinition? = resourceTypesById[id.lowercase()]

    fun resourceTypeByEndpoint(endpoint: String): ResourceTypeDefinition? =
        resourceTypesById.values.firstOrNull { it.endpoint.equals(endpoint, ignoreCase = true) }

    /** The core schema of [type]. */
    fun coreSchema(type: ResourceTypeDefinition): SchemaDefinition =
        schema(type.schemaUrn) ?: error("Core schema ${type.schemaUrn} of ${type.id} is not registered")

    /**
     * Resolves [path] against [type]. A path without a schema URN refers to the core schema.
     * Returns null when the attribute (or sub-attribute) is unknown, or when its schema is not part of [type].
     */
    fun resolve(type: ResourceTypeDefinition, path: AttributePath): ResolvedAttribute? {
        if (path.schemaUrn == null || path.schemaUrn.equals(type.schemaUrn, ignoreCase = true)) {
            CommonAttributes.find(path.name)?.let { common ->
                val sub = path.subAttribute?.let { common.subAttribute(it) ?: return null }
                return ResolvedAttribute(coreSchema(type), common, sub, isCommon = true)
            }
        }
        val schemaUrn = path.schemaUrn ?: type.schemaUrn
        val schema = schema(schemaUrn) ?: return null
        if (!schema.id.equals(type.schemaUrn, ignoreCase = true) && !type.hasExtension(schema.id)) return null
        val attribute = schema.attribute(path.name) ?: return null
        val sub = path.subAttribute?.let { attribute.subAttribute(it) ?: return null }
        return ResolvedAttribute(schema, attribute, sub)
    }

    class Builder {
        private val schemas = LinkedHashMap<String, SchemaDefinition>()
        private val resourceTypes = LinkedHashMap<String, ResourceTypeDefinition>()

        fun schema(schema: SchemaDefinition) = apply {
            require(schema.id.lowercase() !in schemas) { "Schema ${schema.id} is already registered" }
            schemas[schema.id.lowercase()] = schema
        }

        fun resourceType(type: ResourceTypeDefinition) = apply {
            require(type.id.lowercase() !in resourceTypes) { "Resource type ${type.id} is already registered" }
            resourceTypes[type.id.lowercase()] = type
        }

        /** Adds an extension schema and attaches it to an already registered resource type. */
        fun extension(resourceTypeId: String, schema: SchemaDefinition, required: Boolean = false) = apply {
            schema(schema)
            val type = resourceTypes[resourceTypeId.lowercase()]
                ?: throw IllegalArgumentException("Resource type $resourceTypeId is not registered")
            resourceTypes[resourceTypeId.lowercase()] =
                type.copy(extensions = type.extensions + SchemaExtension(schema.id, required))
        }

        fun build(): ScimSchemaRegistry {
            for (type in resourceTypes.values) {
                for (urn in type.allSchemaUrns) {
                    require(urn.lowercase() in schemas) { "Resource type ${type.id} uses unregistered schema $urn" }
                }
            }
            return ScimSchemaRegistry(schemas.toMap(), resourceTypes.toMap())
        }
    }

    companion object {
        /**
         * User with the Enterprise User extension, and Group. Which of them a server actually exposes is
         * decided by the store's capabilities, not by the registry.
         */
        fun default(): ScimSchemaRegistry = Builder()
            .schema(CoreSchemas.USER)
            .schema(CoreSchemas.ENTERPRISE_USER)
            .schema(CoreSchemas.GROUP)
            .resourceType(CoreSchemas.USER_RESOURCE_TYPE)
            .resourceType(CoreSchemas.GROUP_RESOURCE_TYPE)
            .build()
    }
}

/** An attribute path resolved against the registry. [subAttribute] is set for paths like `name.givenName`. */
data class ResolvedAttribute(
    val schema: SchemaDefinition,
    val attribute: AttributeDefinition,
    val subAttribute: AttributeDefinition?,
    /** True for `id`, `externalId` and `meta` (RFC 7643 §3.1), which belong to no schema. */
    val isCommon: Boolean = false,
) {
    /** The schema URN to use when addressing this attribute inside a document; null for the core schema. */
    fun extensionUrn(type: ResourceTypeDefinition): String? =
        if (isCommon || schema.id.equals(type.schemaUrn, ignoreCase = true)) null else schema.id

    /** The definition the path points at: the sub-attribute if there is one. */
    val target: AttributeDefinition get() = subAttribute ?: attribute
}
