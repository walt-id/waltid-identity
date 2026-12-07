package id.walt.commons.web.plugins

import id.walt.commons.web.SerializableWebException
import id.walt.crypto.exceptions.KeyAlreadyExistsException
import id.walt.crypto.exceptions.KeySerializationException
import id.walt.errors.HttpStatusError
import io.klogging.logger
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import kotlinx.serialization.json.*
import redis.clients.jedis.exceptions.JedisException
import kotlin.reflect.jvm.jvmName


private val logger = logger("Web exception")

fun Application.configureStatusPages() {
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            logger.error(cause)
            val status = statusCodeForException(cause)
            call.respond(status, exceptionMap(cause, status))
        }
    }
}

internal fun statusCodeForException(cause: Throwable): HttpStatusCode = when (cause) {
    // Before the type rules below: a status error may also be, e.g., an IllegalArgumentException.
    is HttpStatusError -> HttpStatusCode.fromValue(cause.status)
    is KeyAlreadyExistsException -> HttpStatusCode.Conflict
    is KeySerializationException -> HttpStatusCode.InternalServerError
    is NotFoundException -> HttpStatusCode.NotFound
    is IllegalArgumentException -> HttpStatusCode.BadRequest
    is BadRequestException -> HttpStatusCode.BadRequest
    // Ktor raises this when a request body cannot be deserialized into the expected type. It extends
    // IOException rather than BadRequestException, so without this branch a malformed body reaches the
    // catch-all below and is reported as 500, blaming the server for the caller's payload.
    is ContentTransformationException -> HttpStatusCode.BadRequest
    // A malformed Content-Type header (e.g. `Content-Type: ;`) is the caller's mistake, not a server error.
    is BadContentTypeFormatException -> HttpStatusCode.BadRequest
    is IllegalStateException -> HttpStatusCode.InternalServerError
    is JedisException -> HttpStatusCode.InternalServerError
    else -> HttpStatusCode.InternalServerError
}

fun exceptionMap(cause: Throwable, status: HttpStatusCode): JsonObject =
    if (cause is SerializableWebException) {
        Json.encodeToJsonElement(cause).jsonObject
    } else {
        val bodyError = humanizeRequestBodyError(cause)
        JsonObject(
            mutableMapOf<String, JsonElement>(
                "exception" to JsonPrimitive(true),
                "id" to JsonPrimitive(cause::class.simpleName ?: cause::class.jvmName),
                "status" to JsonPrimitive(status.description),
                "code" to JsonPrimitive(status.value.toString()),
                "message" to JsonPrimitive(bodyError?.message ?: cause.message)
            ).apply {
                if (bodyError != null) {
                    if (bodyError.details.isNotEmpty()) {
                        put("details", bodyError.detailsJsonObject())
                    }
                } else {
                    var underlyingCause = cause.cause
                    var errorCounter = 1

                    while (underlyingCause != null) {
                        put(
                            "cause${errorCounter}_exception",
                            JsonPrimitive(underlyingCause::class.simpleName ?: underlyingCause::class.jvmName)
                        )
                        if (logger.isTraceEnabled()) {
                            put("cause${errorCounter}_message", JsonPrimitive(underlyingCause.message))
                        }
                        underlyingCause = underlyingCause.cause
                        errorCounter++
                    }
                }
            })
    }
