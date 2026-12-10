package id.walt.wallet2

import id.walt.commons.web.plugins.configureStatusPages
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.server.WalletResolver
import id.walt.wallet2.server.handlers.Wallet2RouteHandler.registerWallet2Routes
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.walt.wallet2.stores.inmemory.InMemoryWalletStore
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WalletManagementInputValidationTest {
    @Test
    fun `wallet creation accepts defaults but never substitutes them for an invalid body`() = testApplication {
        val wallets = InMemoryWalletStore()
        application { walletRoutes(wallets) }
        for (body in listOf("{", "[]", "null", " ", """{"keyStoreIds":42}""", """{"keyStoreIds":["missing"]}""")) {
            val response = client.post("/wallet") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, "$body: ${response.bodyAsText()}")
            assertEquals(emptyList(), wallets.listWalletIds().toList())
        }
        assertEquals(HttpStatusCode.Created, client.post("/wallet").status)
        assertEquals(HttpStatusCode.Created, client.post("/wallet") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }.status)
        assertEquals(2, wallets.listWalletIds().toList().size)
    }

    @Test
    fun `DID import rejects malformed documents without writing a substitute`() = testApplication {
        val didStore = InMemoryDidStore()
        val wallets = InMemoryWalletStore()
        wallets.saveWallet(Wallet("existing-wallet", didStore = didStore))
        application { walletRoutes(wallets) }
        val did = "did:example:imported"
        for (document in listOf("{", "[]", "null", "42")) {
            val response = client.post("/wallet/existing-wallet/dids/import") {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("did", did); put("document", document) }.toString())
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertNull(didStore.getDid(did))
        }
        val document = buildJsonObject { put("id", did) }
        val response = client.post("/wallet/existing-wallet/dids/import") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("did", did); put("document", document.toString()) }.toString())
        }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        assertEquals(document, didStore.getDid(did)?.document)
        assertEquals(HttpStatusCode.NoContent, client.put("/wallet/existing-wallet/dids/$did/set-default").status)
        assertEquals(did, wallets.loadWallet("existing-wallet")?.defaultDidId)
    }

    @Test
    fun `defaults require an existing wallet resource and leave defaults unchanged on failure`() = testApplication {
        val keys = InMemoryKeyStore()
        val keyId = keys.addKey(JWKKey.generate(KeyType.secp256r1))
        val wallets = InMemoryWalletStore()
        wallets.saveWallet(Wallet("existing-wallet", keyStores = listOf(keys), didStore = InMemoryDidStore()))
        application { walletRoutes(wallets) }
        assertEquals(HttpStatusCode.NoContent, client.put("/wallet/existing-wallet/keys/$keyId/set-default").status)
        for (resource in listOf("keys/missing", "dids/did:example:missing")) {
            assertEquals(HttpStatusCode.NotFound, client.put("/wallet/existing-wallet/$resource/set-default").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/wallet/existing-wallet/$resource").status)
        }
        assertEquals(keyId, wallets.loadWallet("existing-wallet")?.defaultKeyId)
        assertNull(wallets.loadWallet("existing-wallet")?.defaultDidId)
        for (body in listOf("""{"key":{}}""", """{"key":{"type":"unsupported"}}""")) {
            val response = client.post("/wallet/existing-wallet/keys/import") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertEquals(1, keys.listKeys().toList().size)
        }
    }

    @Test
    fun `reported wallet operations reject malformed bodies before processing them`() = testApplication {
        val wallets = InMemoryWalletStore()
        wallets.saveWallet(Wallet("existing-wallet"))
        application { walletRoutes(wallets) }
        val routes = listOf(
            "keys/import", "keys/generate", "dids/create", "dids/import", "credentials/import",
            "credentials/present", "credentials/present/match-credentials",
            "credentials/receive", "credentials/receive/sign-proof", "credentials/receive/fetch-credential",
            "credentials/receive/request-token", "credentials/receive/request-nonce", "credentials/receive/deferred",
            "credentials/receive/exchange-code", "credentials/receive/authorization-url",
        )
        for (route in routes) {
            val response = client.post("/wallet/existing-wallet/$route") {
                contentType(ContentType.Application.Json)
                setBody("{")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, "$route: ${response.bodyAsText()}")
            assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
            Json.parseToJsonElement(response.bodyAsText())
        }
    }

    private fun Application.walletRoutes(wallets: InMemoryWalletStore) {
        install(ContentNegotiation) { json() }
        configureStatusPages()
        routing {
            registerWallet2Routes(object : WalletResolver {
                override val publicBaseUrl = Url("https://wallet.example")
                override val walletStore = wallets
            })
        }
    }
}
