package id.walt.issuer2.web.plugins

import id.walt.commons.config.ConfigManager
import id.walt.issuer2.testsupport.apiClient
import id.walt.issuer2.testsupport.installIssuer2WithConfigFiles
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Issuer2CorsTest {
    private val origin = "https://wallet.example"

    @AfterEach
    fun clearConfig() {
        ConfigManager.preclear()
    }

    @Test
    fun `any origin may use protocol routes but not management routes by default`() = testApplication {
        installIssuer2WithConfigFiles()
        val client = apiClient()

        for (path in listOf(
            "/.well-known/openid-credential-issuer/openid4vci",
            "/.well-known/oauth-authorization-server/openid4vci",
            "/.well-known/jwt-vc-issuer/openid4vci",
            "/openid4vci/jwks",
        )) {
            val response = client.get(path) { header(HttpHeaders.Origin, origin) }
            assertEquals(HttpStatusCode.OK, response.status, path)
            assertEquals("*", response.headers[HttpHeaders.AccessControlAllowOrigin], path)
            assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials], path)
        }
        for (path in listOf("/issuer2/profiles", "/issuer2/sessions")) {
            assertEquals(HttpStatusCode.OK, client.get(path).status, path)
            val response = client.get(path) { header(HttpHeaders.Origin, origin) }
            assertEquals(HttpStatusCode.Forbidden, response.status, path)
            assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin], path)
        }

        suspend fun preflight(path: String) = client.options(path) {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "Content-Type, Authorization, DPoP")
        }
        for (path in listOf("/openid4vci/token", "/openid4vci/credential")) {
            assertEquals("*", preflight(path).headers[HttpHeaders.AccessControlAllowOrigin], path)
        }
        val offers = preflight("/issuer2/credential-offers")
        assertEquals(HttpStatusCode.Forbidden, offers.status)
        assertNull(offers.headers[HttpHeaders.AccessControlAllowOrigin])
    }
}
