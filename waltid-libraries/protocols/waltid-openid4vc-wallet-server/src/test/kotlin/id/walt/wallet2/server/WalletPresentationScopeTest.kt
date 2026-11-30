package id.walt.wallet2.server

import id.walt.wallet2.data.Wallet
import id.walt.wallet2.server.handlers.Wallet2RouteHandler.registerWallet2Routes
import id.walt.wallet2.stores.inmemory.InMemoryWalletStore
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

class WalletPresentationScopeTest {
    @Test
    fun `presentation routes use exact wallet lookup rather than wildcard matching`() = testApplication {
        val wallets = InMemoryWalletStore()
        wallets.saveWallet(Wallet("existing-wallet"))
        val resolver = object : WalletResolver {
            override val publicBaseUrl = Url("https://wallet.example")
            override val walletStore = wallets
        }
        application {
            install(ContentNegotiation) { json() }
            routing { registerWallet2Routes(resolver) }
        }
        for (walletId in listOf("*", "missing-wallet")) {
            for (operation in listOf("resolve-request", "match-credentials", "reject")) {
                assertEquals(HttpStatusCode.NotFound, client.post("/wallet/$walletId/credentials/present/$operation").status)
            }
        }
        val response = client.post("/wallet/existing-wallet/credentials/present/match-credentials") {
            contentType(ContentType.Application.Json)
            setBody("""{"dcqlQuery":{"credentials":[{"id":"pid","format":"dc+sd-jwt","meta":{"vct_values":["test"]}}]},"credentials":[]}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `inline credential matching enforces authentication and wallet ownership`() = testApplication {
        val wallets = InMemoryWalletStore()
        wallets.saveWallet(Wallet("owner-wallet"))
        wallets.linkWalletToAccount("owner", "owner-wallet")
        val resolver = object : WalletResolver {
            override val publicBaseUrl = Url("https://wallet.example")
            override val walletStore = wallets
        }
        application {
            install(ContentNegotiation) { json() }
            routing { registerWallet2Routes(resolver, getAccountId = { request.header("X-Test-Account") }) }
        }
        for (operation in listOf("resolve-request", "match-credentials", "reject")) {
            val path = "/wallet/owner-wallet/credentials/present/$operation"
            assertEquals(HttpStatusCode.Unauthorized, client.post(path).status)
            assertEquals(HttpStatusCode.Forbidden, client.post(path) { header("X-Test-Account", "other") }.status)
        }
    }
}
