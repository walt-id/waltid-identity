package id.walt.mcp

import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

class Param(val name: String, val type: String, val description: String, val required: Boolean = true)

/** Tool arguments, with errors the model can act on. */
class Args(private val json: JsonObject) {
    fun string(name: String): String = optionalString(name) ?: throw ServiceException("$name is required.")

    fun optionalString(name: String): String? = read(name, "a string") { json.string(name) }

    fun flag(name: String): Boolean =
        read(name, "true or false") { (json[name] as? JsonPrimitive)?.booleanOrNull } ?: false

    fun optionalObject(name: String): JsonObject? = read(name, "an object") { json[name] as? JsonObject }

    fun optionalArray(name: String): JsonArray? = read(name, "an array") { json[name] as? JsonArray }

    private fun <T : Any> read(name: String, expected: String, value: () -> T?): T? {
        if (json[name] == null || json[name] is JsonNull) return null
        return value() ?: throw ServiceException("$name must be $expected.")
    }
}

fun Server.tool(
    name: String,
    description: String,
    params: List<Param> = emptyList(),
    readOnly: Boolean = false,
    handler: suspend ClientConnection.(Args) -> JsonElement,
) = addTool(
    name = name,
    description = description,
    inputSchema = ToolSchema(
        properties = JsonObject(params.associate { param ->
            param.name to JsonObject(
                mapOf("type" to JsonPrimitive(param.type), "description" to JsonPrimitive(param.description)),
            )
        }),
        required = params.filter { it.required }.map { it.name },
    ),
    toolAnnotations = ToolAnnotations(readOnlyHint = readOnly, destructiveHint = if (readOnly) null else false),
) { request ->
    try {
        CallToolResult(content = listOf(TextContent(handler(Args(request.arguments ?: JsonObject(emptyMap()))).toString())))
    } catch (e: ServiceException) {
        CallToolResult(content = listOf(TextContent(e.message.orEmpty())), isError = true)
    }
}

fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

fun JsonObject.bool(name: String): Boolean = (this[name] as? JsonPrimitive)?.booleanOrNull == true

fun JsonObject.objects(name: String): List<JsonObject> = (this[name] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

/** For fields the services always send; anything else means an incompatible service version. */
fun JsonObject.required(name: String): String =
    string(name) ?: throw ServiceException("The service response has no $name. Check that its version is supported.")

fun JsonElement.asObject(): JsonObject =
    this as? JsonObject ?: throw ServiceException("The service returned an unexpected response.")

fun JsonElement.asObjects(): List<JsonObject> =
    (this as? JsonArray)?.map { it.asObject() } ?: throw ServiceException("The service returned an unexpected response.")
