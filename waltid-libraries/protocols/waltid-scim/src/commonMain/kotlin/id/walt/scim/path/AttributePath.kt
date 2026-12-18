package id.walt.scim.path

/**
 * `[schemaUrn ":"] name ["." subAttribute]` from RFC 7644 §3.10, without filters.
 *
 * [schemaUrn] is null when the path does not name a schema, which means the resource type's core schema.
 */
data class AttributePath(
    val schemaUrn: String?,
    val name: String,
    val subAttribute: String? = null,
) {
    /** The path as written in SCIM, fully qualified when [schemaUrn] is set. */
    override fun toString(): String = buildString {
        if (schemaUrn != null) append(schemaUrn).append(':')
        append(name)
        if (subAttribute != null) append('.').append(subAttribute)
    }

    /** Case-insensitive equality, as SCIM attribute names and URNs ignore case. */
    fun sameAs(other: AttributePath): Boolean =
        (schemaUrn ?: "").equals(other.schemaUrn ?: "", ignoreCase = true) &&
            name.equals(other.name, ignoreCase = true) &&
            (subAttribute ?: "").equals(other.subAttribute ?: "", ignoreCase = true)

    /** This path with the sub-attribute dropped. */
    val parent: AttributePath get() = copy(subAttribute = null)

    companion object {
        private val NAME = Regex("^[A-Za-z\$][A-Za-z0-9_\\-\$]*$")

        /**
         * Parses [raw]. A leading URN is matched against [knownSchemaUrns] first, longest match wins, so
         * `urn:…:enterprise:2.0:User:manager.value` splits correctly. An unknown URN falls back to splitting at the
         * last ':'.
         *
         * @throws IllegalArgumentException if [raw] is not a valid attribute path.
         */
        fun parse(raw: String, knownSchemaUrns: Collection<String> = emptyList()): AttributePath {
            val text = raw.trim()
            require(text.isNotEmpty()) { "Empty attribute path" }

            var schemaUrn: String? = null
            var rest = text
            if (text.startsWith("urn:", ignoreCase = true)) {
                val known = knownSchemaUrns
                    .filter { text.length > it.length + 1 && text.startsWith(it, ignoreCase = true) && text[it.length] == ':' }
                    .maxByOrNull { it.length }
                if (known != null) {
                    schemaUrn = known
                    rest = text.substring(known.length + 1)
                } else {
                    val idx = text.lastIndexOf(':')
                    require(idx > 0 && idx < text.length - 1) { "Invalid attribute path: $raw" }
                    schemaUrn = text.substring(0, idx)
                    rest = text.substring(idx + 1)
                }
            }

            val parts = rest.split('.')
            require(parts.size in 1..2) { "Invalid attribute path: $raw" }
            parts.forEach { require(NAME.matches(it)) { "Invalid attribute name '$it' in path: $raw" } }
            return AttributePath(schemaUrn, parts[0], parts.getOrNull(1))
        }
    }
}
