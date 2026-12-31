package id.walt.openid4vp.conformance

import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.sun.net.httpserver.HttpServer
import id.walt.openid4vp.conformance.adapter.HttpWalletOutcome
import id.walt.openid4vp.conformance.adapter.WalletHolderInteraction
import id.walt.openid4vp.conformance.adapter.presentationUrl
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestResponse
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletCredentialFixture
import id.walt.openid4vp.conformance.wallet.WalletCredentialIssuer
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.server.WalletResolver
import id.walt.wallet2.server.handlers.Wallet2RouteHandler.registerWallet2Routes
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.walt.wallet2.stores.inmemory.InMemoryWalletStore
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.parseQueryString
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*

class WalletHolderInteractionTest {
    private val fixture = DcApiFixture()
    private val signing = SignedDcApiFixture(fixture)
    private val objectToServe = AtomicReference<String>()
    private val fetches = AtomicInteger()
    private val posts = CopyOnWriteArrayList<String>()

    private suspend fun wallet() = Wallet("fixture", keyStores = listOf(InMemoryKeyStore().apply {
        addCrypto2Key(WalletCredentialIssuer().holderCrypto2Key())
    }))

    private fun serve(data: JsonObject) = objectToServe.set(
        signing.signedRequest(data, origin = null).getValue("request").jsonPrimitive.content,
    )

    @Test
    fun retainedHttpRefusalFetchesOnceAndOnlyPostsTheWalletErrorAfterNotification() =
        checkRetainedPreview(WalletCredentialFixture.SD_JWT_VC_DCQL)

    @Test
    fun retainedMdocRefusalUsesTheOriginalPreview() = checkRetainedPreview(WalletCredentialFixture.MDOC_DCQL)

    private fun checkRetainedPreview(dcql: JsonObject) = runBlocking {
        val wallet = wallet()
        withInvalidRequests(dcql) { created, query, payload, code ->
            var prompts = 0
            var notify = false
            val holder = WalletHolderInteraction(wallet, signing.trust) { testId, mode, actual ->
                assertEquals("id", testId)
                assertEquals("direct_post.jwt", mode)
                assertEquals(code, actual)
                assertTrue(posts.isEmpty())
                prompts++
                notify
            }
            serve(JsonObject(payload + ("response_uri" to JsonPrimitive("${created.url}/other"))))
            assertNull(holder.reviewHttp(created.copy(url = "${created.url}/other"), query))
            assertEquals(0, fetches.get())
            assertNull(holder.reviewHttp(created, query))
            assertEquals(0, prompts)
            serve(payload)
            val cancel = WalletHolderInteraction(wallet, signing.trust) { _, _, _ -> throw CancellationException() }
            assertFailsWith<CancellationException> { cancel.reviewHttp(created, query) }
            assertNull(holder.reviewHttp(created, query))
            assertEquals(1, prompts)
            assertTrue(posts.isEmpty())
            notify = true
            fetches.set(0)
            val outcome = assertIs<HttpWalletOutcome.Transmission>(holder.reviewHttp(created, query))
            assertEquals(true, outcome.result.transmissionSuccess)
            assertEquals(200, outcome.result.httpStatus)
            assertEquals(2, prompts)
            assertEquals(1, fetches.get())
        }
    }

    @Test
    fun api2ForwardsSdJwtPreviewErrors() = checkApi2(WalletCredentialFixture.SD_JWT_VC_DCQL)

    @Test
    fun api2ForwardsMdocPreviewErrors() = checkApi2(WalletCredentialFixture.MDOC_DCQL)

    private fun checkApi2(dcql: JsonObject) = testApplication {
        val wallet = wallet()
        val resolver = object : WalletResolver {
            override val publicBaseUrl = Url("https://wallet.example")
            override val walletStore = InMemoryWalletStore()
        }
        resolver.walletStore.saveWallet(wallet)
        application {
            install(ContentNegotiation) { json() }
            routing {
                registerWallet2Routes(
                    resolver, getAccountId = null, attestationAssembler = null, clientIdTrustConfiguration = signing.trust,
                )
            }
        }
        suspend fun post(action: String, body: JsonObject): JsonObject {
            val response = client.post("/wallet/${wallet.id}/credentials/present/$action") {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
            assertEquals(HttpStatusCode.OK, response.status)
            return Json.parseToJsonElement(response.bodyAsText()).jsonObject
        }

        withInvalidRequests(dcql) { created, query, payload, code ->
            serve(payload)
            val url = presentationUrl(query)
            val preview = post("preview", buildJsonObject { put("requestUrl", url) })
            assertFalse(preview.getValue("valid").jsonPrimitive.boolean)
            assertEquals("${created.url}/responseuri", preview.getValue("responseUri").jsonPrimitive.content)
            assertEquals("original", preview.getValue("state").jsonPrimitive.content)
            val detected = preview.getValue("error").jsonObject.getValue("code").jsonPrimitive.content
            assertEquals(code.code, detected)
            assertTrue(posts.isEmpty())

            // Simulate explicit notification only against this fixed local request.
            val result = post("reject", buildJsonObject {
                put("requestUrl", url)
                put("errorCode", detected)
            })
            assertTrue(result.getValue("transmission_success").jsonPrimitive.boolean)
        }
    }

    private suspend fun withInvalidRequests(
        dcql: JsonObject,
        exercise: suspend (CreateTestResponse, String, JsonObject, OID4VPErrorCode) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/test/id/requesturi/") { exchange ->
            exchange.use {
                fetches.incrementAndGet()
                val jwt = objectToServe.get().encodeToByteArray()
                it.responseHeaders.add("Content-Type", "application/oauth-authz-req+jwt")
                it.sendResponseHeaders(200, jwt.size.toLong())
                it.responseBody.write(jwt)
            }
        }
        server.createContext("/test/id/responseuri") { exchange ->
            exchange.use {
                posts += it.requestBody.readAllBytes().decodeToString()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, 2)
                it.responseBody.write("{}".encodeToByteArray())
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/test/id"
            val uri = "$base/requesturi/${"a".repeat(64)}"
            val query = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", "verifier2")
                parameters.append("request_uri", uri)
            }.build().encodedQuery
            val credentialId = dcql.getValue("credentials").jsonArray.single().jsonObject
                .getValue("id").jsonPrimitive.content
            val transaction = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"type":"unknown","credential_ids":["$credentialId"]}""".encodeToByteArray(),
            )
            for ((module, code) in listOf(
                "missing-nonce" to OID4VPErrorCode.INVALID_REQUEST,
                "unknown-transaction-data-type" to OID4VPErrorCode.INVALID_TRANSACTION_DATA,
            )) {
                val created = CreateTestResponse("id", "oid4vp-1final-wallet-negative-test-$module", base)
                val payload = buildJsonObject {
                    put("response_type", "vp_token")
                    put("response_mode", "direct_post.jwt")
                    put("response_uri", "$base/responseuri")
                    put("state", "original")
                    put("dcql_query", dcql)
                    if (code == OID4VPErrorCode.INVALID_TRANSACTION_DATA) {
                        put("nonce", "nonce")
                        put("transaction_data", buildJsonArray { add(transaction) })
                    }
                }
                exercise(created, query, payload, code)
                val form = parseQueryString(posts.single())
                assertEquals(setOf("response"), form.names())
                val encrypted = JWEObject.parse(requireNotNull(form.getAll("response")).single())
                encrypted.decrypt(ECDHDecrypter(fixture.recipient))
                assertEquals(buildJsonObject {
                    put("error", code.code)
                    put("state", "original")
                }, Json.parseToJsonElement(encrypted.payload.toString()))
                posts.clear()
                fetches.set(0)
            }
        } finally {
            server.stop(0)
        }
    }
}
