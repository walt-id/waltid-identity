package id.walt.credentials.issuance

import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.Option
import com.nfeld.jsonpathkt.kotlinx.resolveOrNull
import id.walt.errors.ClientRequestException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import com.jayway.jsonpath.JsonPath as JaywayJsonPath
import com.nfeld.jsonpathkt.JsonPath as KotlinxJsonPath

/** Copies login claims along configured JSON paths without exposing claim values in diagnostics. */
object IssuerClaimPathMapping {
    fun validateDestination(destination: JsonObject, paths: List<String>) {
        paths.forEachIndexed { index, path ->
            requireNotNull(resolve(destination, path, "credential data", index)) {
                "JSON path #${index + 1} does not exist or evaluates to null in credential data"
            }
        }
    }

    fun map(source: JsonObject, destination: JsonObject, mappings: Map<String, String>): JsonObject {
        val values = mappings.keys.mapIndexed { index, path ->
            resolve(source, path, "login claims", index)
                ?: throw ClientRequestException("JSON path #${index + 1} does not exist or evaluates to null in login claims")
        }
        validateDestination(destination, mappings.values.toList())

        return try {
            val configuration = Configuration.defaultConfiguration()
                .addOptions(Option.SUPPRESS_EXCEPTIONS, Option.DEFAULT_PATH_LEAF_TO_NULL)
            val provider = configuration.jsonProvider()
            val document = provider.parse(Json.encodeToString(destination))

            // DocumentContext.set logs the new value at DEBUG. The compiled path setter does not.
            mappings.values.forEachIndexed { index, path ->
                JaywayJsonPath.compile(path).set<Any>(
                    document, kotlinxSerializationJsonToJsonSmartTypeConversion(values[index]), configuration,
                )
            }
            Json.decodeFromString(provider.toJson(document))
        } catch (_: RuntimeException) {
            // Parser and mapping exceptions may contain the original JSON in their messages.
            throw IllegalArgumentException("Could not apply JSON path mappings to credential data")
        }
    }

    private fun resolve(document: JsonObject, path: String, target: String, index: Int): JsonElement? =
        try {
            document.resolveOrNull(path = KotlinxJsonPath.compile(path))
        } catch (_: RuntimeException) {
            throw IllegalArgumentException("Invalid JSON path #${index + 1} for $target")
        }

    private fun kotlinxSerializationJsonToJsonSmartTypeConversion(
        element: JsonElement,
    ): Any = when (element) {
        is JsonPrimitive -> when {
            element.isString -> element.content
            element.booleanOrNull != null -> element.boolean
            element.intOrNull != null -> element.int
            element.longOrNull != null -> element.long
            element.floatOrNull != null -> element.float
            element.doubleOrNull != null -> element.double
            else -> error("JsonPrimitive to JsonSmart conversion case that should be unreachable")
        }

        is JsonObject -> element.toMutableMap<String, Any>().apply {
            forEach { (key, value) ->
                this[key] = kotlinxSerializationJsonToJsonSmartTypeConversion(value as JsonElement)
            }
        }

        is JsonArray -> element.map {
            kotlinxSerializationJsonToJsonSmartTypeConversion(it)
        }
    }
}
