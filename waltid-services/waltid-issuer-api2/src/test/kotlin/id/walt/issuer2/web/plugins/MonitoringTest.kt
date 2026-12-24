package id.walt.issuer2.web.plugins

import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Test
import org.slf4j.Logger
import org.slf4j.helpers.NOPLogger
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MonitoringTest {
    @Test
    fun `access log masks external login data without changing the redirect`() = testApplication {
        val messages = ConcurrentLinkedQueue<String>()
        environment {
            log = object : Logger by NOPLogger.NOP_LOGGER {
                override fun isInfoEnabled() = true
                override fun info(msg: String) { messages.add(msg) }
            }
        }
        val target = "https://wallet.example/callback?code=private-code"
        application {
            configureMonitoring()
            routing {
                get("/external_login/{request}") { call.respondRedirect(target) }
            }
        }

        val response = createClient { followRedirects = false }.get("/external_login/private-envelope?state=private-state")
        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals(target, response.headers[HttpHeaders.Location])
        val access = messages.single { "/external_login/" in it }
        assertTrue("private-" !in access)
        assertTrue(Regex("""302 Found: GET /external_login/\[redacted] in \d+ ms""").matches(access))
    }
}
