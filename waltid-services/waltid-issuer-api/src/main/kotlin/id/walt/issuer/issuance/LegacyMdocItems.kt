package id.walt.issuer.issuance

import id.walt.crypto.utils.Base64Utils.decodeFromBase64
import id.walt.mdoc.dataelement.ByteStringElement
import id.walt.mdoc.dataelement.DataElement
import id.walt.mdoc.dataelement.FullDateElement
import id.walt.mdoc.dataelement.ListElement
import id.walt.mdoc.dataelement.MapElement
import id.walt.mdoc.dataelement.MapKey
import id.walt.mdoc.dataelement.TDateElement
import id.walt.mdoc.dataelement.json.toDataElement
import id.walt.mdoc.doc.MDocBuilder
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

private const val MDL_NAMESPACE = "org.iso.18013.5.1"

internal fun MDocBuilder.addLegacyMdocItems(namespaces: Map<String, JsonObject>): MDocBuilder = apply {
    namespaces.forEach { (namespace, claims) ->
        claims.forEach { (name, value) ->
            val element = if (namespace == MDL_NAMESPACE) mdlElement(name, value) else value.toDataElement()
            addItemToSign(namespace, name, element)
        }
    }
}

private fun mdlElement(name: String, value: JsonElement): DataElement = when (name) {
    "birth_date" -> value.parseDate(name) { FullDateElement(LocalDate.parse(it)) }
    "issue_date", "expiry_date" -> value.parseDate(name) { date ->
        if (date.contains('T', ignoreCase = true)) parseMdlTDate(date) else FullDateElement(LocalDate.parse(date))
    }
    "portrait_capture_date" -> value.parseDate(name) { date ->
        val timestamp = if (date.contains('T', ignoreCase = true)) date else "${LocalDate.parse(date)}T00:00:00Z"
        parseMdlTDate(timestamp)
    }
    "driving_privileges" -> if (value is JsonArray) ListElement(value.map(::drivingPrivilegeElement)) else value.toDataElement()
    "portrait" -> (value as? JsonPrimitive)?.takeIf { it.isString }
        ?.let { runCatching { ByteStringElement(it.content.decodeFromBase64()) }.getOrNull() }
        ?: value.toDataElement()
    else -> value.toDataElement()
}

private fun parseMdlTDate(timestamp: String): TDateElement {
    val parsed = Instant.parse(timestamp)
    return TDateElement(Instant.fromEpochSeconds(parsed.epochSeconds))
}

private fun drivingPrivilegeElement(value: JsonElement): DataElement {
    if (value !is JsonObject) return value.toDataElement()
    return MapElement(value.entries.associate { (name, field) ->
        val element = when (name) {
            "issue_date", "expiry_date" -> field.parseDate("driving_privileges.$name") { FullDateElement(LocalDate.parse(it)) }
            else -> field.toDataElement()
        }
        MapKey(name) to element
    })
}

private inline fun JsonElement.parseDate(name: String, parse: (String) -> DataElement): DataElement {
    require(this is JsonPrimitive && isString) { "$name must be an ISO date string" }
    return try {
        parse(content)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("$name must be an ISO date string")
    }
}
