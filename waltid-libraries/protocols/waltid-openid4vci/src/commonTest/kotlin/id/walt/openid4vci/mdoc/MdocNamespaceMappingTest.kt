package id.walt.openid4vci.mdoc

import id.walt.openid4vci.metadata.issuer.CredentialDisplay
import id.walt.openid4vci.metadata.issuer.CredentialDisplayLogo
import id.walt.w3c.issuance.dataFunctions
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class MdocNamespaceMappingTest {

    @Test
    fun `mdoc namespace mapping drops primitive and unknown keys`() {
        val credentialData = buildJsonObject {
            putJsonObject("org.iso.18013.5.1") { put("given_name", "Jane") }
        }
        val mapping = buildJsonObject {
            put("org.iso.18013.5.1", "<uuid>")
            put("validFrom", "<timestamp>")
            putJsonObject("org.iso.18013.5.1.unknown") { put("given_name", "<uuid>") }
        }
        assertNull(mapping.mdocNamespaceMapping(credentialData))
    }

    @Test
    fun `mdoc merge replaces arrays and evaluates nested templates`() = runTest {
        val credentialData = buildJsonObject {
            putJsonObject("org.iso.18013.5.1") {
                putJsonArray("administrative_number") { add("original") }
                put("issuing_authority", "original-authority")
                put("unmapped", "<issuerId>")
            }
        }
        val mapping = buildJsonObject {
            putJsonObject("org.iso.18013.5.1") {
                put("issuing_authority", "<issuerId>")
                putJsonArray("administrative_number") {
                    add("<issuerId>")
                    add("mapped-value")
                }
            }
        }
        val merged = credentialData.mergeMdocPayloadWithMapping(
            mapping = mapping,
            context = mapOf("issuerId" to JsonPrimitive("https://issuer.example")),
            issuedAt = Instant.parse("2024-02-29T23:59:59.999Z"),
        )
        val namespace = merged.getValue("org.iso.18013.5.1") as JsonObject
        assertEquals("<issuerId>", namespace.getValue("unmapped").jsonPrimitive.content)
        assertEquals("https://issuer.example", namespace.getValue("issuing_authority").jsonPrimitive.content)
        assertEquals(
            listOf("https://issuer.example", "mapped-value"),
            namespace.getValue("administrative_number").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `mdoc date functions use one UTC instant and remain local to mdoc mappings`() = runTest {
        assertNull(dataFunctions["date"])
        assertNull(dataFunctions["date-in"])
        assertNull(dataFunctions["date-before"])
        val credentialData = buildJsonObject {
            putJsonObject("org.iso.18013.5.1") {
                put("issue_date", "2019-10-20")
                put("expiry_date", "2024-10-20")
            }
        }
        val mapping = buildJsonObject {
            putJsonObject("org.iso.18013.5.1") {
                put("issue_date", "<date>")
                put("expiry_date", "<date-in:365d>")
                put("previous_date", "<date-before:1d>")
            }
        }
        val merged = credentialData.mergeMdocPayloadWithMapping(
            mapping = mapping,
            context = emptyMap(),
            issuedAt = Instant.parse("2024-02-29T23:59:59.999Z"),
        )
        val namespace = merged.getValue("org.iso.18013.5.1") as JsonObject
        val issueDate = namespace.getValue("issue_date").jsonPrimitive.content
        val expiryDate = namespace.getValue("expiry_date").jsonPrimitive.content
        assertEquals("2024-02-29", issueDate)
        assertEquals("2025-02-28", expiryDate)
        assertEquals("2024-02-28", namespace.getValue("previous_date").jsonPrimitive.content)
    }

    @Test
    fun `display mapping uses issuer2 logo URI with optional alternative text`() = runTest {
        val data = buildJsonObject { putJsonObject("org.iso.23220.1") {} }
        val mapping = buildJsonObject {
            putJsonObject("org.iso.23220.1") { put("display", "<display>") }
        }
        val display = CredentialDisplay(name = "Photo ID", logo = CredentialDisplayLogo(uri = "https://issuer.example/logo"))
        val merged = data.mergeMdocPayloadWithMapping(
            mapping = mapping,
            context = emptyMap(),
            issuedAt = Instant.parse("2024-02-29T23:59:59Z"),
            display = listOf(display),
        )
        val mapped = merged.getValue("org.iso.23220.1").jsonObject.getValue("display").jsonArray.single().jsonObject
        assertEquals("Photo ID", mapped.getValue("name").jsonPrimitive.content)
        assertEquals(buildJsonObject { put("url", "https://issuer.example/logo") }, mapped.getValue("logo"))
    }
}
