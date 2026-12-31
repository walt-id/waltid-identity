package id.walt.scim.errors

import id.walt.errors.StatusException
import id.walt.scim.ScimUrns
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** `scimType` values from RFC 7644 §3.12, Table 9. */
enum class ScimType(val value: String) {
    INVALID_FILTER("invalidFilter"),
    TOO_MANY("tooMany"),
    UNIQUENESS("uniqueness"),
    MUTABILITY("mutability"),
    INVALID_SYNTAX("invalidSyntax"),
    INVALID_PATH("invalidPath"),
    NO_TARGET("noTarget"),
    INVALID_VALUE("invalidValue"),
    INVALID_VERS("invalidVers"),
    SENSITIVE("sensitive"),
}

/**
 * Every failure the library reports. It carries the HTTP status, the optional `scimType` and the `detail`,
 * and renders the SCIM error body (RFC 7644 §3.12) with [toJson].
 *
 * [retryAfterSeconds] is set for 503 responses that the client should retry.
 */
open class ScimException(
    status: Int,
    val scimType: ScimType?,
    val detail: String,
    val retryAfterSeconds: Int? = null,
    cause: Throwable? = null,
) : StatusException(status, detail, cause) {

    fun toJson(): JsonObject = buildJsonObject {
        put("schemas", JsonArray(listOf(JsonPrimitive(ScimUrns.ERROR))))
        scimType?.let { put("scimType", it.value) }
        put("detail", detail)
        // RFC 7644 §3.12: "status" is a JSON string.
        put("status", status.toString())
    }

    override fun toString(): String =
        "ScimException(status=$status, scimType=${scimType?.value}, detail=$detail)"

    companion object {
        fun badRequest(type: ScimType, detail: String) = ScimException(400, type, detail)
        fun unauthorized(detail: String = "Authentication required") = ScimException(401, null, detail)
        fun forbidden(detail: String) = ScimException(403, null, detail)
        fun notFound(detail: String) = ScimException(404, null, detail)

        /** RFC 7644 §3.3: a uniqueness conflict on create or update is a 409. */
        fun uniqueness(detail: String) = ScimException(409, ScimType.UNIQUENESS, detail)
        fun preconditionFailed(detail: String) = ScimException(412, null, detail)
        fun payloadTooLarge(detail: String) = ScimException(413, null, detail)
        fun unsupportedMediaType(detail: String) = ScimException(415, null, detail)
        fun preconditionRequired(detail: String) = ScimException(428, null, detail)
        fun tooManyRequests(detail: String, retryAfterSeconds: Int) =
            ScimException(429, null, detail, retryAfterSeconds = retryAfterSeconds)

        /** 400 `tooMany`: the result is too large for the server to return (RFC 7644 §3.12). */
        fun tooMany(detail: String) = ScimException(400, ScimType.TOO_MANY, detail)

        /** 403 `sensitive`: sensitive data in the request URI (RFC 7644 §7.5.2). */
        fun sensitive(detail: String) = ScimException(403, ScimType.SENSITIVE, detail)
        fun internal(detail: String, cause: Throwable? = null) = ScimException(500, null, detail, cause = cause)
        fun notImplemented(detail: String) = ScimException(501, null, detail)
        fun unavailable(detail: String, retryAfterSeconds: Int) =
            ScimException(503, null, detail, retryAfterSeconds = retryAfterSeconds)
    }
}
