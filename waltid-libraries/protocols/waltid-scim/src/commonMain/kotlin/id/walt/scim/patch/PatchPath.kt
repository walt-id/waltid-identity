package id.walt.scim.patch

import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.filter.Filter
import id.walt.scim.filter.FilterParser
import id.walt.scim.path.AttributePath

/**
 * A PATCH path: `PATH = attrPath / valuePath [subAttr]` (RFC 7644 §3.5.2), for example `title`,
 * `name.givenName`, `emails[type eq "work"]` or `emails[type eq "work"].value`.
 *
 * [attribute] never carries a sub-attribute; it lives in [subAttribute] whether or not a [filter] is present.
 * Array indexes, move and copy do not exist in SCIM.
 */
data class PatchPath(
    val attribute: AttributePath,
    val filter: Filter? = null,
    val subAttribute: String? = null,
) {
    init {
        require(attribute.subAttribute == null) { "Use PatchPath.subAttribute for the sub-attribute" }
    }

    override fun toString(): String = buildString {
        append(attribute)
        if (filter != null) append("[…]")
        if (subAttribute != null) append('.').append(subAttribute)
    }

    companion object {
        private val NAME = Regex("^[A-Za-z\$][A-Za-z0-9_\\-\$]*$")

        /** Parses [raw]. Every failure is 400 `invalidPath`, including a malformed value filter. */
        fun parse(raw: String, knownSchemaUrns: Collection<String>, filterParser: FilterParser): PatchPath {
            val text = raw.trim()
            val open = text.indexOf('[')
            if (open < 0) {
                val path = attributePath(text, knownSchemaUrns)
                return PatchPath(path.parent, null, path.subAttribute)
            }
            val close = text.lastIndexOf(']')
            if (close < open) invalid(raw)
            val head = attributePath(text.substring(0, open), knownSchemaUrns)
            if (head.subAttribute != null) invalid(raw)
            val tail = text.substring(close + 1)
            val sub = when {
                tail.isEmpty() -> null
                tail.startsWith('.') && NAME.matches(tail.substring(1)) -> tail.substring(1)
                else -> invalid(raw)
            }
            val filter = try {
                filterParser.parse(text.substring(open + 1, close))
            } catch (e: ScimException) {
                throw ScimException.badRequest(ScimType.INVALID_PATH, "Invalid value filter in path $raw: ${e.detail}")
            }
            return PatchPath(head, filter, sub)
        }

        private fun attributePath(text: String, knownSchemaUrns: Collection<String>): AttributePath = try {
            AttributePath.parse(text, knownSchemaUrns)
        } catch (e: IllegalArgumentException) {
            invalid(text)
        }

        private fun invalid(raw: String): Nothing =
            throw ScimException.badRequest(ScimType.INVALID_PATH, "Invalid path: $raw")
    }
}
