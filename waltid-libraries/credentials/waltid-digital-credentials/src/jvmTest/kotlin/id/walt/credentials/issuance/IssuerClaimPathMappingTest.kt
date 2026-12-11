package id.walt.credentials.issuance

import id.walt.errors.ClientFacingError
import id.walt.errors.ClientRequestException
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class IssuerClaimPathMappingTest {
    private val claims = buildJsonObject { put("name", "private-login-value") }
    private val credential = buildJsonObject { put("name", "private-credential-value") }

    @Test
    fun `maps a login claim into the credential data`() {
        val result = IssuerClaimPathMapping.map(claims, credential, mapOf("$.name" to "$.name"))
        assertEquals(JsonPrimitive("private-login-value"), result["name"])
        assertEquals(JsonPrimitive("private-credential-value"), credential["name"])
    }

    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun `mapping does not log replacement values even with Jayway debug enabled`() {
        val category = "com.jayway.jsonpath.internal.JsonContext"
        val levelProperty = "org.slf4j.simpleLogger.log.$category"
        val previousLevel = System.getProperty(levelProperty)
        val previousError = System.err
        val captured = ByteArrayOutputStream()
        PrintStream(captured, true, Charsets.UTF_8).use { output ->
            try {
                System.setProperty(levelProperty, "debug")
                System.setErr(output)
                LoggerFactory.getLogger(category).debug("JSONPath debug probe")
                IssuerClaimPathMapping.map(claims, credential, mapOf("$.name" to "$.name"))
            } finally {
                System.setErr(previousError)
                if (previousLevel == null) System.clearProperty(levelProperty)
                else System.setProperty(levelProperty, previousLevel)
            }
        }
        val output = captured.toString(Charsets.UTF_8)
        assertContains(output, "JSONPath debug probe")
        assertFalse("private-login-value" in output)
        assertFalse("private-credential-value" in output)
    }

    @Test
    fun `a missing login claim is a caller refusal`() {
        val error = assertFailsWith<ClientRequestException> {
            IssuerClaimPathMapping.map(claims, credential, mapOf("$.missing" to "$.name"))
        }
        assertEquals("JSON path #1 does not exist or evaluates to null in login claims", error.message)
        assertNull(error.cause)
    }

    @Test
    fun `reports invalid and missing paths without including their inputs`() {
        for ((mapping, expectedMessage) in listOf(
            mapOf("$.name" to "$.missing") to "JSON path #1 does not exist or evaluates to null in credential data",
            mapOf("$['private-path-value" to "$.name") to "Invalid JSON path #1 for login claims",
        )) {
            val error = assertFailsWith<IllegalArgumentException> {
                IssuerClaimPathMapping.map(claims, credential, mapping)
            }
            assertFalse(error is ClientFacingError)
            assertEquals(expectedMessage, error.message)
            assertNull(error.cause)
        }
    }

    @Test
    fun `suppresses errors from unparsable replacement values`() {
        val claims = JsonObject(mapOf("details" to JsonObject(mapOf(
            "private-login-key" to JsonNull,
        ))))
        val error = assertFailsWith<IllegalArgumentException> {
            IssuerClaimPathMapping.map(claims, credential, mapOf("$.details" to "$.name"))
        }
        assertEquals("Could not apply JSON path mappings to credential data", error.message)
        assertFalse(error.stackTraceToString().contains("private-login-key"))
        assertNull(error.cause)
    }
}
