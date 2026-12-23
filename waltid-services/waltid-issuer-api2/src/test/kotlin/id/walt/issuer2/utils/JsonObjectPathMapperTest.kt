package id.walt.issuer2.utils

import id.walt.credentials.issuance.MdlLoginClaimMapping
import id.walt.mdoc.issuance.MdlAge
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class JsonObjectPathMapperTest {

    @Test
    fun `maps numeric exact age into absent null and existing mDL destinations`() {
        val agePath = "$['${MdlAge.NAMESPACE}']['${MdlAge.AGE_IN_YEARS}']"
        val claimsMapping = mapOf("$.age" to agePath)
        val mapping = MdlLoginClaimMapping.forDestinations(claimsMapping.values)
        val source = buildJsonObject { put("age", 36) }

        for (initialAge in listOf(null, JsonNull, JsonPrimitive(35))) {
            val data = JsonObject(mapOf(MdlAge.NAMESPACE to buildJsonObject {
                put(MdlAge.BIRTH_DATE, "1990-08-26")
                initialAge?.let { put(MdlAge.AGE_IN_YEARS, it) }
            }))
            val destination = mapping.prepareDestination(data)
            if (initialAge == JsonPrimitive(35)) assertSame(data, destination)
            JsonObjectPathMapper.validateJsonObjectContainsPaths(destination, listOf(agePath))
            val resolved = JsonObjectPathMapper.fromSourceToDestinationJsonPathsMap(source, destination, claimsMapping)
            assertEquals(JsonPrimitive(36), resolved.getValue(MdlAge.NAMESPACE).jsonObject[MdlAge.AGE_IN_YEARS])
        }
    }

    @Test
    fun `maps ID token claims to mdoc namespace paths with dotted object keys`() {
        val credentialData = JsonObjectPathMapper.fromSourceToDestinationJsonPathsMap(
            source = buildJsonObject {
                put("family_name", "Doe")
                put("given_name", "Jane")
            },
            destination = buildJsonObject {
                put("org.iso.23220.photoid.1", buildJsonObject {
                    put("family_name_unicode", "")
                    put("given_name_unicode", "")
                })
            },
            jsonPathMapConfig = mapOf(
                "$.family_name" to "$.['org.iso.23220.photoid.1'].family_name_unicode",
                "$.given_name" to "$.['org.iso.23220.photoid.1'].given_name_unicode",
            ),
        )

        val namespace = credentialData["org.iso.23220.photoid.1"]!!.jsonObject
        assertEquals("Doe", namespace["family_name_unicode"]!!.jsonPrimitive.content)
        assertEquals("Jane", namespace["given_name_unicode"]!!.jsonPrimitive.content)
    }

    @Test
    fun `maps quoted source claim keys with dots`() {
        val credentialData = JsonObjectPathMapper.fromSourceToDestinationJsonPathsMap(
            source = buildJsonObject {
                put("family.name", "Doe")
            },
            destination = buildJsonObject {
                put("credentialSubject", buildJsonObject {
                    put("familyName", "")
                })
            },
            jsonPathMapConfig = mapOf(
                "$.['family.name']" to "$.credentialSubject.familyName",
            ),
        )

        assertEquals(
            "Doe",
            credentialData["credentialSubject"]!!.jsonObject["familyName"]!!.jsonPrimitive.content,
        )
    }
}
