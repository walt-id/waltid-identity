package id.walt.openid4vp.conformance

import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.sun.net.httpserver.HttpServer
import id.walt.openid4vp.conformance.adapter.HttpWalletOutcome
import id.walt.openid4vp.conformance.adapter.WalletHolderInteraction
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestResponse
import id.walt.openid4vp.conformance.wallet.WalletCredentialIssuer
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import io.ktor.http.URLBuilder
import io.ktor.http.parseQueryString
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
    @Test
    fun retainedHttpRefusalFetchesOnceAndOnlyPostsTheWalletErrorAfterNotification() = runBlocking {
        val fixture = DcApiFixture()
        val signing = SignedDcApiFixture(fixture)
        val objectToServe = AtomicReference<String>()
        val fetches = AtomicInteger()
        val posts = CopyOnWriteArrayList<String>()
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
            val wallet = Wallet("fixture", keyStores = listOf(InMemoryKeyStore().apply {
                addCrypto2Key(WalletCredentialIssuer().holderCrypto2Key())
            }))
            val transaction = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"type":"unknown","credential_ids":["pid"]}""".encodeToByteArray(),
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
                    put("dcql_query", fixture.data.getValue("dcql_query"))
                    if (code == OID4VPErrorCode.INVALID_TRANSACTION_DATA) {
                        put("nonce", "nonce")
                        put("transaction_data", buildJsonArray { add(transaction) })
                    }
                }
                fun serve(data: JsonObject) = objectToServe.set(
                    signing.signedRequest(data, origin = null).getValue("request").jsonPrimitive.content,
                )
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
                serve(JsonObject(payload + ("response_uri" to JsonPrimitive("$base/other"))))
                assertNull(holder.reviewHttp(created.copy(url = "$base/other"), query))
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
