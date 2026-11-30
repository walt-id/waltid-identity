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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CorsConfigurationTest {
    @Test
    fun `embedded service module keeps closed defaults without registered configuration`() = corsTest(null) {
        assertEquals(HttpStatusCode.OK, client.get("/").status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/") { header(HttpHeaders.Origin, "null") }.status)
    }

    @Test
    fun `default startup rejects cross-origin and null-origin requests`() = corsTest("webPort = 3000") {
        assertEquals(HttpStatusCode.OK, client.get("/").status)
        for (origin in listOf("null", "https://untrusted.example")) {
            val response = client.get("/") { header(HttpHeaders.Origin, origin) }
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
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
        for (origin in listOf("null", "*", "https://*.example", "https://ui.example/path", "https://user:password@ui.example")) {
            assertFailsWith<Exception> {
                corsTest("""corsAllowedOrigins = ["$origin"]""") { startApplication() }
            }
        }
    }

    private fun corsTest(config: String?, assertions: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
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
                ConfigManager.loadConfig(ConfigManager.ConfigData(id, WebConfig::class), emptyArray()).getOrThrow()
            }
            application {
                configureCors()
                routing { get("/") { call.respondText("ok") } }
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
