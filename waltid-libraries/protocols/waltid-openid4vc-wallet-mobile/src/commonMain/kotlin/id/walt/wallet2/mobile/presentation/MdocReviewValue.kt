package id.walt.wallet2.mobile.presentation

import id.walt.crypto.utils.JsonUtils.toJsonElement
import id.walt.crypto.utils.toJsonObjectKey
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.json.JsonElement

/** A signed value is safe to review only if every map key stays distinct in the displayed JSON. */
@OptIn(ExperimentalSerializationApi::class)
internal fun CborElement.toReviewValueOrNull(): JsonElement? {
    fun unambiguous(value: CborElement): Boolean = when (value) {
        is CborMap -> {
            val names = mutableSetOf<String>()
            value.entries.all { (key, child) -> names.add(key.toJsonObjectKey()) && unambiguous(child) }
        }
        is CborArray -> value.all { unambiguous(it) }
        else -> true
    }
    return if (unambiguous(this)) toJsonElement() else null
}
