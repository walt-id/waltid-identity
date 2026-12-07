package id.walt.wallet2.mobile.digitalcredentials

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal fun JsonPrimitive.toPlatformValue(): Any = when {
    isString -> content
    booleanOrNull != null -> requireNotNull(booleanOrNull)
    longOrNull != null -> requireNotNull(longOrNull)
    doubleOrNull != null -> requireNotNull(doubleOrNull)
    else -> content
}

internal const val MAX_MATCHER_VALUE_LENGTH = 128
