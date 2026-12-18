package id.walt.openid4vp.conformance

import id.walt.commons.web.plugins.configureStatusPages
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.conformance.adapter.*
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.PresentCredentialRequest
import id.walt.wallet2.handlers.WalletPresentationHandler
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation as ServerContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.net.ServerSocket
import kotlin.test.*

internal fun VpWalletHttpObserver.receiveFixture(request: HttpRequestData) =
    requireNotNull(receive(requireNotNull(request.headers[INVOCATION_HEADER]),
        PresentCredentialRequest(Url(presentationUrl(request.url.encodedQuery)))))

class VpWalletHttpObserverTest {
    @Test
    fun onlyTypedWalletValidationCanEstablishLocalRejection() = runBlocking {
        val adapterPort = ServerSocket(0).use { it.localPort }
        val observer = VpWalletHttpObserver(adapterPort)
        val wallet = Wallet("test", staticKey = JWKKey.generate(KeyType.secp256r1))
        var calls = 0
        val backend = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            configureStatusPages()
            install(ServerContentNegotiation) { json() }
            install(observer.plugin)
            routing {
                post("/wallet/test/credentials/present") {
                    val request = call.receive<PresentCredentialRequest>()
                    calls++
                    when (request.requestUrl.parameters["fixture"]) {
                        "bad" -> throw IllegalArgumentException("Unrelated input error")
                        "failed" -> call.respond(HttpStatusCode.UnprocessableEntity, mapOf("error" to "invalid_request"))
                        "success" -> call.respond(WalletPresentResult(transmissionSuccess = true))
                        else -> call.respond(WalletPresentationHandler.presentCredentialWithTrust(
                            wallet, request, transactionDataTypeRegistry = TransactionDataTypeRegistry(),
                            clientIdTrustConfiguration = ClientIdTrustConfiguration(),
                        ))
                    }
                }
            }
        }.start(wait = false)
        val adapter = VpWalletConformanceAdapter(
            "http://127.0.0.1:${backend.engine.resolvedConnectors().single().port}",
            adapterPort, wallet.id,
        )
        HttpClient { install(ContentNegotiation) { json() } }.use { client ->
            try {
                adapter.start(client)
                val endpoint = adapter.authorizationEndpoint
                assertNull(observer.deliver(client, endpoint))
                assertEquals(0, calls)
                assertNull(observer.deliver(client, "$endpoint?fixture=bad"))
                assertNull(observer.deliver(client, "$endpoint?fixture=failed"))
                // Exercise Wallet2's real refusal of an unsigned request for a signed client.
                assertEquals(HttpWalletOutcome.LocalRejection,
                    observer.deliver(client, "$endpoint?client_id=x509_san_dns%3Averifier.example"))
                val sent = assertIs<HttpWalletOutcome.Transmission>(observer.deliver(client, "$endpoint?fixture=success"))
                assertEquals(true, sent.result.transmissionSuccess)
                assertEquals(4, calls)
            } finally {
                adapter.stop()
                backend.stop(100, 1000)
            }
        }
    }

    @Test
    fun unmatchedReplayedAndMalformedResponsesAreNeverEvidence() = runTest {
        val observer = VpWalletHttpObserver()
        val requestUrl = "https://adapter.example/authorize?state=current"
        var previousId: String? = null
        var index = 0
        HttpClient(MockEngine { request ->
            assertEquals("127.0.0.1", request.url.host)
            val id = requireNotNull(request.headers[INVOCATION_HEADER])
            previousId?.let {
                assertNotEquals(it, id)
                assertNull(observer.receive(it, PresentCredentialRequest(Url(presentationUrl("state=current")))))
            }
            previousId = id
            val body = when (index++) {
                0 -> """{"transmission_success":true}"""
                1 -> {
                    assertNull(observer.receive(id, PresentCredentialRequest(Url(presentationUrl("state=other")))))
                    """{"transmission_success":true}"""
                }
                else -> {
                    observer.receiveFixture(request).returned(WalletPresentResult(transmissionSuccess = true))
                    assertNull(observer.receive(id, PresentCredentialRequest(Url(presentationUrl("state=current")))))
                    if (index == 3) "malformed" else """{"transmission_success":false}"""
                }
            }
            respond(body)
        }).use { client ->
            repeat(4) { assertNull(observer.deliver(client, requestUrl)) }
        }
    }
}
