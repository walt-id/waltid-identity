package id.walt.credentials.mapping

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

data class FunctionCall(
    val func: String,
    val history: Map<String, JsonElement>?,
    val context: Map<String, JsonElement>,
    val args: String?,
) {
    fun fromContext(): JsonElement =
        context[func] ?: throw IllegalArgumentException("Cannot find in context: $func")
}

/** The context and function history for one credential mapping. */
class MappingExpressionEvaluator(
    private val functions: Map<String, suspend (FunctionCall) -> JsonElement>,
    private val context: Map<String, JsonElement> = emptyMap(),
    private val history: MutableMap<String, JsonElement> = mutableMapOf(),
) {
    companion object {
        fun functionName(expression: String): String =
            expression.substring(1, expression.length - 1).substringBefore(':')
    }

    suspend fun evaluate(functionCall: String): JsonElement {
        val cmdLine = functionCall.substring(1, functionCall.length - 1)
        val cmd = functionName(functionCall)
        val func = functions[cmd]
            ?: throw IllegalArgumentException("Unknown dynamic data function \"$cmd\" at call: $functionCall")

        val hasArgs = cmd.length < cmdLine.length

        val result = if (hasArgs) {
            val args = cmdLine.substring(cmd.length + 1)
            func.invoke(FunctionCall(cmd, history, context, args))
        } else {
            try {
                func.invoke(FunctionCall(cmd, null, context, null))
            } catch (e: NullPointerException) {
                throw IllegalArgumentException("Could not execute dynamic data function \"$cmd\" - missing argument! At function call: $cmdLine")
            }
        }
        if (result is JsonPrimitive) {
            history[cmd] = result
        }

        return result
    }
}
