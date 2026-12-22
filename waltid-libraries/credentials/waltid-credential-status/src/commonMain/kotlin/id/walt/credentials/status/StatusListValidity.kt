package id.walt.credentials.status

import id.walt.policies2.vc.policies.status.Values
import id.walt.policies2.vc.policies.status.model.W3CEntry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.floor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

internal fun w3cStatusListType(entryType: String): String = when (entryType) {
    Values.BITSTRING_STATUS_LIST_ENTRY -> Values.BITSTRING_STATUS_LIST
    Values.STATUS_LIST_2021_ENTRY -> Values.STATUS_LIST_2021
    Values.REVOCATION_LIST_2020_ENTRY -> Values.REVOCATION_LIST_2020
    else -> fail(CheckFailure.Reason.INVALID_LIST)
}

/** Validate signed list claims on every use, including a previously cached response. */
internal fun w3cStatusListValidity(payload: JsonObject, entry: W3CEntry, now: Instant): Pair<Instant?, Duration?> {
    val vc = payload["vc"] as? JsonObject ?: payload
    val from = listOfNotNull(payload.instantClaim("nbf"), vc.dateClaim("validFrom"), vc.dateClaim("issuanceDate")).maxOrNull()
    val expiry = listOfNotNull(payload.instantClaim("exp"), vc.dateClaim("validUntil"), vc.dateClaim("expirationDate")).minOrNull()
    if (from != null && now < from || expiry != null && now >= expiry) fail(CheckFailure.Reason.INVALID_VALIDITY)
    for (id in listOfNotNull(vc["id"], payload["jti"])) {
        if (id !is JsonPrimitive || !id.isString || id.content != entry.uri) fail(CheckFailure.Reason.INVALID_LIST)
    }
    val type = w3cStatusListType(entry.type)
    if ("${type}Credential" !in statusStringValues(vc["type"])) fail(CheckFailure.Reason.INVALID_LIST)
    val subject = vc["credentialSubject"] as? JsonObject ?: fail(CheckFailure.Reason.INVALID_LIST)
    return expiry to if (type == Values.BITSTRING_STATUS_LIST) subject.nonnegativeLongClaim("ttl")?.milliseconds else null
}

internal fun statusStringValues(value: JsonElement?): List<String> {
    val values = if (value is JsonArray) value else listOfNotNull(value)
    if (values.isEmpty()) fail(CheckFailure.Reason.INVALID_LIST)
    return values.map {
        val string = it as? JsonPrimitive ?: fail(CheckFailure.Reason.INVALID_LIST)
        if (!string.isString || string.content.isBlank()) fail(CheckFailure.Reason.INVALID_LIST)
        string.content
    }
}

internal fun JsonObject.instantClaim(name: String): Instant? = this[name]?.let {
    val value = it as? JsonPrimitive ?: fail(CheckFailure.Reason.INVALID_VALIDITY)
    if (value.isString) fail(CheckFailure.Reason.INVALID_VALIDITY)
    value.longOrNull?.let { epoch -> Instant.fromEpochSeconds(epoch) }
        ?: value.doubleOrNull?.takeIf { number -> number.isFinite() }?.let { number ->
            val seconds = floor(number)
            Instant.fromEpochSeconds(seconds.toLong(), ((number - seconds) * 1_000_000_000).toLong())
        } ?: fail(CheckFailure.Reason.INVALID_VALIDITY)
}

internal fun JsonObject.nonnegativeLongClaim(name: String): Long? = this[name]?.let {
    val number = it as? JsonPrimitive ?: fail(CheckFailure.Reason.INVALID_LIST)
    if (number.isString) fail(CheckFailure.Reason.INVALID_LIST)
    number.longOrNull?.takeIf { value -> value >= 0 } ?: fail(CheckFailure.Reason.INVALID_LIST)
}

internal fun JsonObject.dateClaim(name: String): Instant? = this[name]?.let {
    Instant.parse((it as? JsonPrimitive)?.contentOrNull ?: fail(CheckFailure.Reason.INVALID_VALIDITY))
}
