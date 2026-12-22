@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.mdoc.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborBoolean
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborFloat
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
    @Test
    fun `explicit datetime mapping keeps whole seconds and UTC`() {
        val config = Json.decodeFromString<JsonElementToCborMappingConfig>(
            """{"type":"string","conversionType":"stringToTDate"}"""
        )
        assertEquals(CborString("2026-01-02T03:04:05Z", 0u),
            config.executeMapping(JsonPrimitive("2026-01-02T04:04:05.987654321+01:00")))
    }

    @Test
    fun `unconfigured nested children retain historical text and numeric values`() {
        val config = Json.decodeFromString<JsonElementToCborMappingConfig>("""{
            "type":"object","entriesConfigMap":{
                "tagged":{"type":"string","conversionType":"stringToFullDate"}
            }}""")
        val mapped = config.executeMapping(Json.parseToJsonElement("""{
            "tagged":"2026-01-02", "plain":"2026-01-02",
            "nested":{"values":["2026-01-02",1.234567890123,true,null]}
        }"""))
        assertEquals(CborMap(mapOf(
            CborString("tagged") to CborString("2026-01-02", 1004u),
            CborString("plain") to CborString("2026-01-02"),
            CborString("nested") to CborMap(mapOf(CborString("values") to CborArray(listOf(
                CborString("2026-01-02"), CborFloat(1.234567890123.toFloat().toDouble()), CborBoolean(true), CborNull(),
            )))),
        )), mapped)
    }

}
