@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.verifier.mobile

import id.walt.cose.coseCompliantCbor
import kotlinx.serialization.cbor.*

private fun preview(value: ByteArray?): CborElement? = value?.let {
    coseCompliantCbor.decodeFromByteArray(CborElement.serializer(), it)
}

internal fun elementText(valueCbor: ByteArray?): String? = when (val value = preview(valueCbor)) {
    is CborString -> value.value
    is CborBoolean -> value.value.toString()
    is CborInteger -> value.longOrNull?.toString() ?: if (value.isPositive) value.absoluteValue.toString() else null
    is CborNull -> "null"
    else -> null
}

internal fun elementBinary(valueCbor: ByteArray?): ByteArray? =
    (preview(valueCbor) as? CborByteString)?.toByteArray()
