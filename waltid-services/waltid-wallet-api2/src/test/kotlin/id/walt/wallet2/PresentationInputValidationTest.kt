package id.walt.wallet2

import id.walt.commons.web.plugins.configureStatusPages
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.server.WalletResolver
import id.walt.wallet2.server.handlers.Wallet2RouteHandler.registerWallet2Routes
import id.walt.wallet2.stores.inmemory.InMemoryWalletStore
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

class PresentationInputValidationTest {
    @Test
    fun `HTTP matching rejects invalid path components instead of ignoring them`() = testApplication {
        val wallets = InMemoryWalletStore()
        wallets.saveWallet(Wallet("existing-wallet"))
        val resolver = object : WalletResolver {
            override val publicBaseUrl = Url("https://wallet.example")
            override val walletStore = wallets
        }
        application {
            install(ContentNegotiation) { json() }
            configureStatusPages()
            routing { registerWallet2Routes(resolver) }
        }
        val paths = mapOf(
            "[\"birthdate\"]" to HttpStatusCode.OK,
            "[\"people\",0,\"name\"]" to HttpStatusCode.OK,
            "[\"people\",null,\"name\"]" to HttpStatusCode.OK,
        ) + listOf("[]", "{}", "-1", "1.5", "true").associate {
            "[\"birthdate\",$it]" to HttpStatusCode.BadRequest
        }
        for ((path, status) in paths) {
            val response = client.post("/wallet/existing-wallet/credentials/present/match-credentials") {
                contentType(ContentType.Application.Json)
                setBody("""{"dcqlQuery":{"credentials":[{"id":"pid","format":"dc+sd-jwt","meta":{"vct_values":["test"]},"claims":[{"path":$path}]}]},"credentials":[]}""")
            }
            assertEquals(status, response.status, response.bodyAsText())
        }
    }
}
