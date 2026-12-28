package id.walt.verifier2

import id.walt.commons.config.ConfigManager
import id.walt.commons.web.plugins.configureStatusPages
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.verifier.openid.models.authorization.VerifierInfoItem
import id.walt.verifier.openid.models.credentials.AttestationFormat
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.VerificationSessionSetup
import id.walt.verifier2.handlers.sessioncreation.registeredAgeQuery
import id.walt.verifier2.handlers.sessioncreation.registrationToken
import io.ktor.http.contentType
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.io.path.deleteIfExists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegistrationPreflightRoutesTest {
    @Test
    fun `creation returns structured client errors and stores only permitted sessions`() = testApplication {
        val configFile = Files.createTempFile("verifier-preflight", ".conf")
        Files.writeString(configFile, """
            urlPrefix = "https://verifier.example/verification-session"
            urlHost = "openid4vp://authorize"
        """.trimIndent())
        ConfigManager.preclear()
        System.setProperty("config.file.verifier-service", configFile.toString())
        ConfigManager.registerConfig("verifier-service", OSSVerifier2ServiceConfig::class)
        ConfigManager.loadConfigs()
        val repository = InMemoryVerificationSessionRepository()
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository, setOf(Verifier2RouteSurface.SESSION_MANAGEMENT)) } }
        }
        try {
            val token = registrationToken(registeredAgeQuery)
            val allowed = CrossDeviceFlowSetup(core = GeneralFlowConfig(
                sessionId = "permitted", dcqlQuery = DcqlQuery(listOf(registeredAgeQuery)),
                verifierInfo = listOf(VerifierInfoItem(AttestationFormat.REGISTRATION_CERT, token)),
            ))
            suspend fun submit(setup: VerificationSessionSetup) = client.post("/verification-session/create") {
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString<VerificationSessionSetup>(setup))
            }
            val success = submit(allowed)
            assertEquals(HttpStatusCode.OK, success.status, success.bodyAsText())
            val stored = assertNotNull(repository.get("permitted")).session
            assertEquals(allowed.core.verifierInfo, stored.authorizationRequest.verifierInfo)
            assertEquals(HttpStatusCode.OK, client.get("/verification-session/permitted/info").status)
            for ((id, setup) in listOf(
                "denied" to allowed.copy(core = allowed.core.copy(sessionId = "denied", dcqlQuery = DcqlQuery(listOf(
                    registeredAgeQuery.copy(claims = listOf(ClaimsQuery(pathStrings = listOf("name")))),
                )))),
                "malformed" to allowed.copy(core = allowed.core.copy(sessionId = "malformed",
                    verifierInfo = listOf(VerifierInfoItem(AttestationFormat.REGISTRATION_CERT, "invalid")))),
                "missing-query" to allowed.copy(core = allowed.core.copy(sessionId = "missing-query", dcqlQuery = null)),
            )) {
                val rejected = submit(setup)
                val body = Json.parseToJsonElement(rejected.bodyAsText()).jsonObject
                assertEquals(HttpStatusCode.BadRequest, rejected.status, body.toString())
                assertEquals("400", body.getValue("code").jsonPrimitive.content)
                assertEquals("RegistrationPreflightException", body.getValue("id").jsonPrimitive.content)
                assertTrue(body.getValue("message").jsonPrimitive.content.isNotBlank())
                assertNull(repository.get(id))
                assertEquals(HttpStatusCode.NotFound, client.get("/verification-session/$id/info").status)
            }
            val withoutRegistration = allowed.copy(core = allowed.core.copy(sessionId = "no-registration", verifierInfo = null))
            assertEquals(HttpStatusCode.OK, submit(withoutRegistration).status)
        } finally {
            ConfigManager.preclear()
            System.clearProperty("config.file.verifier-service")
            configFile.deleteIfExists()
        }
    }
}
