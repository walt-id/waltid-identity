package id.walt.wallet2

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.list.WebConfig
import id.walt.commons.testing.E2ETest
import id.walt.did.dids.DidService
import id.walt.wallet2.server.handlers.CreateWalletRequest
import id.walt.wallet2.server.handlers.WalletCreatedResponse
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wallet2CorsTest {
    private val trusted = "https://wallet.example"

    @Test
    fun `without authentication other origins cannot read stored credentials by default`() = walletTest(WebConfig()) { credentials ->
        assertRejected(credentials, trusted)
    }

    @Test
    fun `listed origin may read stored credentials while others stay rejected`() =
        walletTest(WebConfig(corsAllowedOrigins = listOf("*", trusted))) { credentials ->
            val response = testHttpClient().get(credentials) { header(HttpHeaders.Origin, trusted) }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(trusted, response.headers[HttpHeaders.AccessControlAllowOrigin])
            assertRejected(credentials, "https://other.example")
        }

    private suspend fun E2ETest.assertRejected(path: String, origin: String) {
        val http = testHttpClient()
        assertEquals(HttpStatusCode.OK, http.get(path).status)
        val response = http.get(path) { header(HttpHeaders.Origin, origin) }
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
        val preflight = http.options(path) {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.AccessControlRequestMethod, "GET")
        }
        assertEquals(HttpStatusCode.Forbidden, preflight.status)
        assertNull(preflight.headers[HttpHeaders.AccessControlAllowOrigin])
    }

    private fun walletTest(web: WebConfig, assertions: suspend E2ETest.(String) -> Unit) {
        val host = "127.0.0.1"
        val port = freePort()
        OSSWallet2Service.configureInMemory()
        E2ETest(host, port, failEarly = true).testBlock(
            features = listOf(OSSWallet2FeatureCatalog),
            preload = {
                ConfigManager.preloadConfig("web", web)
                ConfigManager.preloadConfig("wallet-service", OSSWallet2ServiceConfig(publicBaseUrl = Url("http://$host:$port")))
            },
            init = { DidService.minimalInit() },
            module = { wallet2Module(withPlugins = true) },
        ) {
            testAndReturn("CORS policy on stored credentials") {
                val http = testHttpClient()
                val wallet = http.post("/wallet") {
                    contentType(ContentType.Application.Json)
                    setBody(CreateWalletRequest())
                }.body<WalletCreatedResponse>().walletId
                assertions("/wallet/$wallet/credentials")

                val paths = http.get("/api.json").body<JsonObject>().getValue("paths").jsonObject
                assertTrue(paths.values.none { "options" in it.jsonObject },
                    "CORS preflight handlers must not appear in the OpenAPI document")
            }
        }
    }
}
