package id.walt.commons.web.plugins

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.list.WebConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CorsConfigurationTest {
    @Test
    fun `embedded service module opens only public routes without registered configuration`() = corsTest(null) {
        assertOnlyPublicRoutesAreOpen()
    }

    @Test
    fun `default startup opens only public routes`() = corsTest("webPort = 3000") {
        assertOnlyPublicRoutesAreOpen()
    }

    @Test
    fun `empty or wildcard allowlist opens only public routes`() {
        for (config in listOf("corsAllowedOrigins = []", """corsAllowedOrigins = ["*"]""")) {
            corsTest(config) { assertOnlyPublicRoutesAreOpen() }
        }
    }

    @Test
    fun `wildcard with exact origins trusts only those origins on other routes`() = corsTest(
        """corsAllowedOrigins = ["*", "https://ui.example"]""",
    ) {
        assertOnlyPublicRoutesAreOpen()
        val response = client.get("/") { header(HttpHeaders.Origin, "https://ui.example") }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("https://ui.example", response.headers[HttpHeaders.AccessControlAllowOrigin])
        assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials])
        assertPreflightAllowed("/", "https://ui.example", "https://ui.example")
    }

    @Test
    fun `exact origins also restrict public routes`() = corsTest("""corsAllowedOrigins = ["https://ui.example"]""") {
        assertEquals("https://ui.example", client.get("/public") { header(HttpHeaders.Origin, "https://ui.example") }
            .headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals(HttpStatusCode.Forbidden,
            client.get("/public") { header(HttpHeaders.Origin, "https://other.example") }.status)
    }

    @Test
    fun `navigation-only route under a public route never grants CORS`() {
        for (origins in listOf("[]", """["*", "https://ui.example"]""", """["https://ui.example"]""")) {
            corsTest("corsAllowedOrigins = $origins") {
                assertEquals(HttpStatusCode.OK, client.get("/public/navigate").status)
                val response = client.get("/public/navigate") { header(HttpHeaders.Origin, "https://ui.example") }
                for (rejected in listOf(response, preflight("/public/navigate", "https://ui.example"))) {
                    assertEquals(HttpStatusCode.Forbidden, rejected.status)
                    assertNull(rejected.headers[HttpHeaders.AccessControlAllowOrigin])
                }
            }
        }
    }

    @Test
    fun `credentials with any origin fail startup even with exposed headers`() {
        for (origins in listOf("[]", """["*"]""", """["*", "https://ui.example"]""")) {
            assertFailsWith<IllegalArgumentException> {
                corsTest("corsAllowedOrigins = $origins\ncorsAllowCredentials = true", setOf("X-Challenge")) {
                    startApplication()
                }
            }
        }
    }

    @Test
    fun `exposed headers leave the effective credential setting unchanged`() {
        for (credentials in listOf(true, false)) {
            corsTest("corsAllowedOrigins = [\"https://ui.example\"]\ncorsAllowCredentials = $credentials", setOf("X-Challenge")) {
                val response = client.get("/") { header(HttpHeaders.Origin, "https://ui.example") }
                assertEquals("X-Challenge", response.headers[HttpHeaders.AccessControlExposeHeaders])
                assertEquals("true".takeIf { credentials }, response.headers[HttpHeaders.AccessControlAllowCredentials])
            }
        }
        corsTest("webPort = 3000", setOf("X-Challenge")) {
            val response = client.get("/public") { header(HttpHeaders.Origin, "https://ui.example") }
            assertEquals("X-Challenge", response.headers[HttpHeaders.AccessControlExposeHeaders])
            assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials])
        }
    }

    @Test
    fun `startup-loaded allowlist grants only the exact configured origin`() = corsTest(
        """corsAllowedOrigins = ["https://ui.example:8443"]
           corsAllowCredentials = true""".trimIndent(),
    ) {
        val origin = "https://ui.example:8443"
        val response = client.get("/") { header(HttpHeaders.Origin, origin) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(origin, response.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals("true", response.headers[HttpHeaders.AccessControlAllowCredentials])
        for (untrusted in listOf("null", "https://ui.example", "http://ui.example:8443", "https://ui.example.attacker.invalid:8443")) {
            val rejected = client.get("/") { header(HttpHeaders.Origin, untrusted) }
            assertEquals(HttpStatusCode.Forbidden, rejected.status)
            assertNull(rejected.headers[HttpHeaders.AccessControlAllowOrigin])
        }
        val preflight = client.options("/") {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "Content-Type, Authorization")
        }
        assertEquals(HttpStatusCode.OK, preflight.status)
        assertEquals(origin, preflight.headers[HttpHeaders.AccessControlAllowOrigin])
    }

    @Test
    fun `allowlisted requests do not enable credentials by default`() = corsTest(
        """corsAllowedOrigins = ["https://ui.example"]""",
    ) {
        val response = client.get("/") { header(HttpHeaders.Origin, "https://ui.example") }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("https://ui.example", response.headers[HttpHeaders.AccessControlAllowOrigin])
        assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials])
    }

    @Test
    fun `local browser journey is allowed only on its configured port`() = corsTest(
        """corsAllowedOrigins = ["http://127.0.0.1:8074"]""",
    ) {
        assertEquals(HttpStatusCode.OK, client.get("/") { header(HttpHeaders.Origin, "http://127.0.0.1:8074") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/") { header(HttpHeaders.Origin, "http://127.0.0.1:8090") }.status)
    }

    @Test
    fun `invalid origin configuration fails startup`() {
        for (origins in listOf("\"null\"", "\"https://*.example\"", "\"https://ui.example/path\"",
            "\"https://user:password@ui.example\"")) {
            assertFailsWith<Exception> {
                corsTest("corsAllowedOrigins = [$origins]") { startApplication() }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.assertOnlyPublicRoutesAreOpen() {
        for (path in listOf("/", "/public")) assertEquals(HttpStatusCode.OK, client.get(path).status)
        for (origin in listOf("null", "https://other.example", "http://127.0.0.1:8090")) {
            val public = client.get("/public") { header(HttpHeaders.Origin, origin) }
            assertEquals(HttpStatusCode.OK, public.status)
            assertEquals("*", public.headers[HttpHeaders.AccessControlAllowOrigin])
            assertNull(public.headers[HttpHeaders.AccessControlAllowCredentials])
            assertPreflightAllowed("/public", origin, "*")

            val restricted = client.get("/") { header(HttpHeaders.Origin, origin) }
            assertEquals(HttpStatusCode.Forbidden, restricted.status)
            assertNull(restricted.headers[HttpHeaders.AccessControlAllowOrigin])
            val preflight = preflight("/", origin)
            assertEquals(HttpStatusCode.Forbidden, preflight.status)
            assertNull(preflight.headers[HttpHeaders.AccessControlAllowOrigin])
        }
        assertEquals(HttpStatusCode.OK, client.get("/") { header(HttpHeaders.Origin, "http://localhost") }.status)
    }

    private suspend fun ApplicationTestBuilder.preflight(path: String, origin: String) = client.options(path) {
        header(HttpHeaders.Origin, origin)
        header(HttpHeaders.AccessControlRequestMethod, "DELETE")
        header(HttpHeaders.AccessControlRequestHeaders, "Content-Type, Authorization")
    }

    private suspend fun ApplicationTestBuilder.assertPreflightAllowed(path: String, origin: String, allowedOrigin: String) {
        val response = preflight(path, origin)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(allowedOrigin, response.headers[HttpHeaders.AccessControlAllowOrigin])
        assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials])
        fun values(name: String) = response.headers[name].orEmpty().split(",").map { it.trim().lowercase() }
        assertContains(values(HttpHeaders.AccessControlAllowMethods), "delete")
        assertContains(values(HttpHeaders.AccessControlAllowHeaders), "content-type")
        assertContains(values(HttpHeaders.AccessControlAllowHeaders), "authorization")
    }

    private fun corsTest(
        config: String?,
        exposedHeaders: Set<String> = emptySet(),
        assertions: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        val id = "web"
        val property = "config.file.$id"
        val previousProperty = System.getProperty(property)
        val registrations = ConfigManager.registeredConfigurations.toList()
        val loaded = ConfigManager.loadedConfigurations.toMap()
        val preloaded = ConfigManager.preloadedConfigurations.toMap()
        val loaders = ConfigManager.configLoaders.toMap()
        val file = Files.createTempFile("cors-web-config", ".conf")
        try {
            Files.writeString(file, config ?: "webPort = 3000")
            System.setProperty(property, file.toString())
            ConfigManager.registeredConfigurations.removeIf { it.id == id }
            ConfigManager.preloadedConfigurations.remove(id to WebConfig::class)
            if (config != null) {
                ConfigManager.registerConfig(id, WebConfig::class)
                val _ = ConfigManager.loadConfig(ConfigManager.ConfigData(id, WebConfig::class), emptyArray()).getOrThrow()
            }
            application {
                configureCors(exposedHeaders)
                routing {
                    get("/") { call.respondText("ok") }
                    publicCorsRoute("/public").get { call.respondText("ok") }
                    publicCorsRoute("/public").navigationOnlyRoute("/navigate").get { call.respondText("ok") }
                }
            }
            assertions()
        } finally {
            if (previousProperty == null) System.clearProperty(property) else System.setProperty(property, previousProperty)
            ConfigManager.registeredConfigurations.clear()
            ConfigManager.registeredConfigurations.addAll(registrations)
            ConfigManager.loadedConfigurations.clear()
            ConfigManager.loadedConfigurations.putAll(loaded)
            ConfigManager.preloadedConfigurations.clear()
            ConfigManager.preloadedConfigurations.putAll(preloaded)
            ConfigManager.configLoaders.clear()
            ConfigManager.configLoaders.putAll(loaders)
            Files.delete(file)
        }
    }
}
