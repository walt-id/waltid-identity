package id.walt.mcp

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/** A failure whose message may be shown to the MCP client. */
class ServiceException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Calls one walt.id service. Errors never quote the request, because it can hold offers and claims. */
class ServiceClient(
    private val http: HttpClient,
    private val name: String,
    baseUrl: String,
    private val bearerToken: String? = null,
) {
    private val baseUrl = baseUrl.trimEnd('/')

    suspend fun get(path: String): JsonElement = call(HttpMethod.Get, path, null)

    suspend fun post(path: String, body: JsonObject): JsonElement = call(HttpMethod.Post, path, body)

    private suspend fun call(method: HttpMethod, path: String, body: JsonObject?): JsonElement {
        val (status, text) = try {
            val response = http.request(baseUrl + path) {
                this.method = method
                bearerToken?.let { bearerAuth(it) }
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                }
            }
            response.status to response.bodyAsText()
        } catch (e: IOException) {
            throw ServiceException("Cannot reach $name at $baseUrl. Is it running?", e)
        }
        if (!status.isSuccess()) throw ServiceException("$name answered HTTP ${status.value}${status.reason(text)}")
        return try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw ServiceException("$name at $baseUrl returned an unexpected response.", e)
        }
    }

    /** The services describe the caller's mistake in 4xx bodies. 5xx bodies are not meant for callers. */
    private fun HttpStatusCode.reason(body: String): String {
        if (value >= 500) return "."
        val json = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val message = json?.string("message") ?: json?.string("error_description") ?: json?.string("error")
        return message?.let { ": ${it.take(MAX_ERROR_LENGTH)}" } ?: "."
    }

    private companion object {
        const val MAX_ERROR_LENGTH = 500
    }
}

/** IDs come from a model, so only accept values that stay within one path segment. */
fun pathId(name: String, value: String): String {
    if (!value.matches(Regex("[A-Za-z0-9._~-]+")) || value.all { it == '.' }) {
        throw ServiceException("$name is not a valid ID.")
    }
    return value
}

/** Copies the named fields that are present, so new or sensitive service fields are never passed on by accident. */
fun JsonObject.pick(vararg names: String): Map<String, JsonElement> =
    names.mapNotNull { name -> this[name]?.takeIf { it !is JsonNull }?.let { name to it } }.toMap()
