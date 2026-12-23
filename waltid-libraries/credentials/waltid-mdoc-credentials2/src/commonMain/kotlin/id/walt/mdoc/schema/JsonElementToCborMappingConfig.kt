@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.mdoc.schema

import kotlinx.serialization.json.double

import kotlinx.serialization.json.float

import kotlinx.serialization.json.long

import kotlinx.serialization.json.int

import kotlinx.serialization.json.doubleOrNull

import kotlinx.serialization.json.floatOrNull

import kotlinx.serialization.json.longOrNull

import kotlinx.serialization.json.intOrNull

import kotlinx.serialization.json.boolean

import kotlinx.serialization.json.booleanOrNull

import kotlinx.serialization.json.JsonNull

import kotlinx.serialization.cbor.CborNull

import kotlinx.serialization.cbor.CborFloat

import kotlinx.serialization.cbor.CborInteger

import kotlinx.serialization.cbor.CborBoolean

import id.walt.mdoc.encoding.toMdocTDateString

import kotlinx.datetime.LocalDate
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64

/**
 * Shared mdoc JSON-to-CBOR mapping contract for Issuer2 and other current-stack callers.
 * Preserves the existing REST configuration format while producing typed kotlinx CBOR directly.
 */
@JsonClassDiscriminator("type")
@Serializable
sealed class JsonElementToCborMappingConfig {
    abstract fun executeMapping(json: JsonElement): CborElement

    // Explicit mapping configurations preserve legacy text and Float-first numeric conversion;
    // schema inference intentionally has different date and numeric semantics.
    protected fun JsonElement.defaultMapping(): CborElement = when (this) {
        is JsonNull -> CborNull()
        is JsonObject -> CborMap(map { (key, value) -> CborString(key) to value.defaultMapping() }.toMap())
        is JsonArray -> CborArray(map { it.defaultMapping() })
        is JsonPrimitive -> when {
            isString -> CborString(content)
            booleanOrNull != null -> CborBoolean(boolean)
            intOrNull != null -> CborInteger(int.toLong())
            longOrNull != null -> CborInteger(long)
            floatOrNull != null -> CborFloat(float.toDouble())
            doubleOrNull != null -> CborFloat(double)
            else -> CborNull()
        }
    }
}

@Serializable
@SerialName("string")
data class JsonStringToCborMappingConfig(
    val conversionType: StringToCborTypeConversion,
) : JsonElementToCborMappingConfig() {
    override fun executeMapping(json: JsonElement): CborElement {
        require(json is JsonPrimitive && json.isString) {
            "Expected to execute $conversionType from json string, but input $json is not a string primitive"
        }

        val value = json.content
        return when (conversionType) {
            StringToCborTypeConversion.STRING_TO_T_DATE -> CborString(value.toMdocTDateString(), 0u)
            StringToCborTypeConversion.STRING_TO_FULL_DATE -> CborString(LocalDate.parse(value).toString(), 1004u)
            StringToCborTypeConversion.BASE64_STRING_TO_BYTE_STRING -> CborByteString(Base64.decode(value))
            StringToCborTypeConversion.BASE64URL_STRING_TO_BYTE_STRING -> CborByteString(BASE64_URL.decode(value))
        }
    }
}

@Serializable
@SerialName("object")
data class JsonObjectToCborMappingConfig(
    val entriesConfigMap: Map<String, JsonElementToCborMappingConfig>,
) : JsonElementToCborMappingConfig() {
    override fun executeMapping(json: JsonElement): CborElement {
        require(json is JsonObject) {
            "Expected to execute conversion from json object, but input $json is not a json object"
        }
        require(json.keys.containsAll(entriesConfigMap.keys)) {
            "Json keys specified in JSON object config map must all exist in input JSON object"
        }

        return CborMap(
            json.map { (key, value) ->
                CborString(key) to (entriesConfigMap[key]?.executeMapping(value) ?: value.defaultMapping())
            }.toMap()
        )
    }
}

@Serializable
@SerialName("array")
data class JsonArrayToCborMappingConfig(
    val arrayConfig: List<JsonElementToCborMappingConfig>,
) : JsonElementToCborMappingConfig() {
    override fun executeMapping(json: JsonElement): CborElement {
        require(json is JsonArray) {
            "Expected to execute conversion from json array, but input $json is not a json array"
        }
        require(json.size == arrayConfig.size) {
            "Json array sizes (input & config) are not equal"
        }

        return CborArray(arrayConfig.zip(json).map { (config, value) -> config.executeMapping(value) })
    }
}

@Serializable
enum class StringToCborTypeConversion {
    @SerialName("stringToFullDate")
    STRING_TO_FULL_DATE,

    @SerialName("stringToTDate")
    STRING_TO_T_DATE,

    @SerialName("base64StringToByteString")
    BASE64_STRING_TO_BYTE_STRING,

    @SerialName("base64UrlStringToByteString")
    BASE64URL_STRING_TO_BYTE_STRING,
}

private val BASE64_URL = Base64.UrlSafe.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)
