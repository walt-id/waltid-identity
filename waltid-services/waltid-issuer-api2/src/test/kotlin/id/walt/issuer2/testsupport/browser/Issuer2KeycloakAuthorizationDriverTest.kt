package id.walt.issuer2.testsupport.browser

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Issuer2KeycloakAuthorizationDriverTest {
    @Test
    fun followsLoginAndCapturesTheCallbackWithoutRepeatingAuthorization() {
        repeat(3) {
            withLoginServer("expected-state") { driver, authorizeUrl, requests ->
                assertEquals("authorization-code", driver.loginAndGetAuthorizationCode(
                    authorizeUrl, CALLBACK, "expected-state",
                ))
                assertEquals(1, requests.get())
            }
        }
    }

    @Test
    fun rejectsAnUnexpectedCallbackState() {
        withLoginServer("wrong-state") { driver, authorizeUrl, requests ->
            assertFailsWith<AssertionError> {
                driver.loginAndGetAuthorizationCode(authorizeUrl, CALLBACK, "expected-state")
            }
            assertEquals(1, requests.get())
        }
    }

    @Test
    fun reportsAuthorizationErrors() {
        withLoginServer("expected-state", "access_denied") { driver, authorizeUrl, requests ->
            val error = assertFailsWith<IllegalStateException> {
                driver.loginAndGetAuthorizationCode(authorizeUrl, CALLBACK, "expected-state")
            }
            assertTrue(error.message.orEmpty().contains("access_denied"))
            assertEquals(1, requests.get())
        }
    }

    private fun withLoginServer(
        state: String,
        error: String? = null,
        block: (Issuer2KeycloakAuthorizationDriver, String, AtomicInteger) -> Unit,
    ) {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/authorize") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.add("Location", "/realms/test/login")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/realms/test/login") { exchange ->
            if (exchange.requestMethod == "POST") {
                exchange.requestBody.readAllBytes()
                val result = error?.let { "error=$it" } ?: "code=authorization-code"
                exchange.responseHeaders.add("Location", "$CALLBACK?$result&state=$state")
                exchange.sendResponseHeaders(303, -1)
            } else {
                val form = """<form method="post"><input id="username" name="username"><input id="password" name="password" type="password"><button id="kc-login" type="submit">Login</button></form>""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html")
                exchange.sendResponseHeaders(200, form.size.toLong())
                exchange.responseBody.write(form)
            }
            exchange.close()
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val driver = Issuer2KeycloakAuthorizationDriver(
                Issuer2KeycloakTestConfig("$baseUrl/realms/test", "user", "password"),
            )
            block(driver, "$baseUrl/authorize", requests)
        } finally {
            server.stop(0)
        }
    }

    private companion object {
        const val CALLBACK = "http://127.0.0.1:65535/callback"
    }
}
