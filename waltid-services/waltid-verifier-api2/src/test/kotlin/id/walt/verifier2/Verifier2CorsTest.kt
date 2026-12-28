package id.walt.verifier2

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.statics.RunConfiguration
import id.walt.commons.featureflag.CommonsFeatureCatalog
import id.walt.commons.featureflag.FeatureManager
import id.walt.commons.featureflag.OptionalFeature
import id.walt.commons.featureflag.ServiceFeatureCatalog
import id.walt.commons.web.plugins.configureStatusPages
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.VerificationSessionSetup
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreationResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Verifier2CorsTest {
    private val files = mutableListOf<Path>()
    private val repository = InMemoryVerificationSessionRepository()

    @AfterTest
    fun cleanup() {
        for (id in listOf("verifier-service", "web")) System.clearProperty("config.file.$id")
        FeatureManager.preclear()
        ConfigManager.preclear()
        files.forEach { it.deleteIfExists() }
    }

    private suspend fun ApplicationTestBuilder.service(): HttpClient {
        for ((id, contents) in mapOf(
            "verifier-service" to """
                clientId = "verifier"
                urlPrefix = "http://localhost/verification-session"
                urlHost = "openid4vp://authorize"
            """.trimIndent(),
            "web" to "humanReadableResultEncoding = false",
        )) {
            val file = Files.createTempFile("wal1686-$id", ".conf")
            files.add(file)
            Files.writeString(file, contents)
            System.setProperty("config.file.$id", file.toString())
        }
        ConfigManager.preclear()
        FeatureManager.preclear()
        FeatureManager.registerCatalog(object : ServiceFeatureCatalog {
            override val baseFeatures = listOf(CommonsFeatureCatalog.webFeature, OSSVerifier2FeatureCatalog.verifierService)
            override val optionalFeatures = emptyList<OptionalFeature>()
        })
        RunConfiguration.args = emptyArray()
        RunConfiguration.configArgs = emptyArray()
        FeatureManager.load(emptyMap())
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            configureHTTP()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }
        return createClient { install(ClientContentNegotiation) { json() } }
    }

    @Test
    fun `any origin may use wallet-facing routes but not session management by default`() = testApplication {
        val http = service()
        val origin = "https://wallet.example"
        val setup: VerificationSessionSetup = CrossDeviceFlowSetup(core = GeneralFlowConfig())
        val session = http.post("/verification-session/create") { contentType(ContentType.Application.Json); setBody(setup) }
            .body<VerificationSessionCreationResponse>().sessionId

        val request = http.get("/verification-session/$session/request") { header(HttpHeaders.Origin, origin) }
        assertEquals(HttpStatusCode.OK, request.status)
        assertEquals("*", request.headers[HttpHeaders.AccessControlAllowOrigin])
        assertNull(request.headers[HttpHeaders.AccessControlAllowCredentials])

        assertEquals(HttpStatusCode.OK, http.get("/verification-session/$session/info").status)
        val info = http.get("/verification-session/$session/info") { header(HttpHeaders.Origin, origin) }
        assertEquals(HttpStatusCode.Forbidden, info.status)
        assertNull(info.headers[HttpHeaders.AccessControlAllowOrigin])

        suspend fun preflight(path: String, method: String) = http.options("/verification-session/$path") {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.AccessControlRequestMethod, method)
            header(HttpHeaders.AccessControlRequestHeaders, "Content-Type")
        }
        for (path in listOf("$session/request", "$session/response")) {
            assertEquals("*", preflight(path, "POST").headers[HttpHeaders.AccessControlAllowOrigin], path)
        }
        for ((path, method) in listOf("create" to "POST", session to "DELETE", "$session/pii" to "DELETE", "$session/info" to "GET")) {
            val response = preflight(path, method)
            assertEquals(HttpStatusCode.Forbidden, response.status, path)
            assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin], path)
        }
    }
}
