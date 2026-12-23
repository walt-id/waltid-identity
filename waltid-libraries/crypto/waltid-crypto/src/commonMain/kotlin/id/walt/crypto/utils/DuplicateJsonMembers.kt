package id.walt.crypto.utils

import id.walt.commons.util.jsonHasDuplicateMembers as sharedJsonHasDuplicateMembers

/**
 * Returns true when [raw] is a JSON text whose objects contain a repeated member name.
 * Rejects containers deeper than 128 levels before the JSON tree parser runs.
 * Malformed strings and excessive nesting throw [IllegalArgumentException].
 */
fun jsonHasDuplicateMembers(raw: String): Boolean =
    sharedJsonHasDuplicateMembers(raw)
