package id.walt.wallet2.handlers

import com.sun.net.httpserver.HttpServer
import id.waltid.openid4vci.wallet.credential.PreparedCredentialRequest
import id.waltid.openid4vci.wallet.token.TokenRequestBuilder
import id.waltid.openid4vci.wallet.token.TokenRequestException
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class IssuanceTransportTest {
    @Test
    fun okHttpCannotResendAConsumedGrantOrCredentialRequest() = runBlocking {
        val tokenCalls = AtomicInteger()
        val credentialCalls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            if (exchange.requestURI.path == "/token") {
                tokenCalls.incrementAndGet()
                exchange.sendResponseHeaders(408, -1)
            } else {
                credentialCalls.incrementAndGet()
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.sendResponseHeaders(503, -1)
            }
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            HttpClient(OkHttp).use { client ->
                val token = TokenRequestBuilder.forPreAuthorizedGrant("test", client)
                val failure = assertFailsWith<TokenRequestException> {
                    token.exchangePreAuthorizedCode("$base/token", "single-use")
                }
                assertEquals(408, failure.statusCode)
                val request = PreparedCredentialRequest("{}", ContentType.Application.Json)
                val response = client.postCredential("$base/credential", request) {}
                assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
                assertEquals(1, tokenCalls.get())
                assertEquals(1, credentialCalls.get())
            }
        } finally {
            server.stop(0)
        }
    }
}
