@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.mdoc.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborBoolean
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborNull
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JsonToCborMappingConfigTest {
    @Test
    fun `existing serialized configuration preserves explicit CBOR tags and binary values`() {
        val config = Json.decodeFromString<JsonElementToCborMappingConfig>("""{
            "type":"object","entriesConfigMap":{
                "birth":{"type":"string","conversionType":"stringToFullDate"},
                "time":{"type":"string","conversionType":"stringToTDate"},
                "portrait":{"type":"string","conversionType":"base64StringToByteString"},
                "urlBytes":{"type":"string","conversionType":"base64UrlStringToByteString"}
            }}""")
        val data = Json.parseToJsonElement("""{
            "birth":"2000-01-02","time":"2026-12-10T01:02:03Z","portrait":"AQID", "urlBytes":"-_8",
            "age_over_18":true,"count":7,"nested":[false,null]
        }""")
        val expected = CborMap(mapOf(
            CborString("birth") to CborString("2000-01-02", 1004u),
            CborString("time") to CborString("2026-12-10T01:02:03Z", 0u),
            CborString("portrait") to CborByteString(byteArrayOf(1, 2, 3)),
            CborString("urlBytes") to CborByteString(byteArrayOf(251.toByte(), 255.toByte())),
            CborString("age_over_18") to CborBoolean(true),
            CborString("count") to CborInteger(7),
            CborString("nested") to CborArray(listOf(CborBoolean(false), CborNull())),
        ))
        assertEquals(expected, config.executeMapping(data))
        // Re-decoding the persisted configuration must preserve its wire contract and behavior.
        val restored = Json.decodeFromString<JsonElementToCborMappingConfig>(Json.encodeToString(JsonElementToCborMappingConfig.serializer(), config))
        assertEquals(expected, restored.executeMapping(data))
    }

    @Test
    fun `invalid values missing object fields and mismatched arrays are rejected`() {
        val date = JsonStringToCborMappingConfig(StringToCborTypeConversion.STRING_TO_FULL_DATE)
        assertFailsWith<IllegalArgumentException> { date.executeMapping(JsonPrimitive(true)) }
        assertFailsWith<IllegalArgumentException> { date.executeMapping(JsonPrimitive("not-a-date")) }
        val obj = JsonObjectToCborMappingConfig(mapOf("required" to date))
        assertFailsWith<IllegalArgumentException> { obj.executeMapping(Json.parseToJsonElement("{}")) }
        assertFailsWith<IllegalArgumentException> { obj.executeMapping(JsonPrimitive("wrong")) }
        val array = JsonArrayToCborMappingConfig(listOf(date))
        assertFailsWith<IllegalArgumentException> { array.executeMapping(Json.parseToJsonElement("[]")) }
        assertEquals(CborArray(listOf(CborString("2000-01-02", 1004u))),
            array.executeMapping(Json.parseToJsonElement("[\"2000-01-02\"]")))
        val bytes = JsonStringToCborMappingConfig(StringToCborTypeConversion.BASE64_STRING_TO_BYTE_STRING)
        assertFailsWith<IllegalArgumentException> { bytes.executeMapping(JsonPrimitive("%%%")) }
    }
}
