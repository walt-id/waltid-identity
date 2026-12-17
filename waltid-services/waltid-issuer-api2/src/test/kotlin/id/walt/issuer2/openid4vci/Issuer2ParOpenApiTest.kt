package id.walt.issuer2.openid4vci

import id.walt.issuer2.controller.openapi.OpenId4VciRoutesDocs
import id.walt.commons.web.modules.OpenApiModule
import io.github.smiley4.ktoropenapi.OpenApi
import io.github.smiley4.ktoropenapi.openApi
import io.github.smiley4.ktoropenapi.post
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.install
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Issuer2ParOpenApiTest {
    @Test
    fun `exported PAR form requires a string callback and keeps extensible string parameters`() = testApplication {
        application {
            install(OpenApi) {
                schemas { generator = OpenApiModule.createGenerator() }
                examples { exampleEncoder = OpenApiModule.createExampleEncoder() }
            }
            routing {
                route("/api.json") { openApi() }
                post("/par", OpenId4VciRoutesDocs.pushedAuthorizationRequest()) {}
            }
        }
        val response = client.get("/api.json")
        assertEquals(200, response.status.value)
        val spec = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        val requestBody = spec.getValue("paths").jsonObject.getValue("/par").jsonObject
            .getValue("post").jsonObject.getValue("requestBody").jsonObject
        assertEquals(JsonPrimitive(true), requestBody["required"])
        val form = requestBody.getValue("content").jsonObject.getValue("application/x-www-form-urlencoded").jsonObject
        val rawSchema = form.getValue("schema").jsonObject
        val reference = rawSchema["\$ref"]?.jsonPrimitive?.content?.substringAfterLast('/')
        val schema = reference?.let {
            spec.getValue("components").jsonObject.getValue("schemas").jsonObject.getValue(it).jsonObject
        } ?: rawSchema
        assertEquals("object", schema.getValue("type").jsonPrimitive.content)
        assertTrue(schema.getValue("required").jsonArray.any { it.jsonPrimitive.content == "redirect_uri" })
        val callback = schema.getValue("properties").jsonObject.getValue("redirect_uri").jsonObject
        assertEquals("string", callback.getValue("type").jsonPrimitive.content)
        assertEquals(1, callback.getValue("minLength").jsonPrimitive.int)
        val pattern = callback.getValue("pattern").jsonPrimitive.content
        assertEquals("""\S""", pattern)
        val callbackPattern = Regex(pattern)
        for (blank in listOf("", " ", "\t\r\n")) {
            assertFalse(callbackPattern.containsMatchIn(blank), "Callback pattern must reject a blank value")
        }
        assertTrue(callbackPattern.containsMatchIn("https://wallet.example/callback"))
        assertEquals("string", schema.getValue("additionalProperties").jsonObject.getValue("type").jsonPrimitive.content)
        val examples = form.getValue("examples").jsonObject
        assertEquals(2, examples.size)
        for (example in examples.values) {
            val value = example.jsonObject.getValue("value").jsonObject
            assertTrue(value.getValue("redirect_uri").jsonPrimitive.content.isNotBlank())
            assertTrue(value.values.all { it is JsonPrimitive && it.isString })
        }
    }
}
