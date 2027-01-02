import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class HttpResponseAssertionsTest {
    @Test
    fun responseAssertionsRetainTheResponseAndRejectUnexpectedStatuses() = testApplication {
        application {
            routing {
                get("/success") { call.respond(HttpStatusCode.OK, "ok") }
                get("/failure") { call.respond(HttpStatusCode.BadRequest, "invalid") }
                get("/redirect") { call.respond(HttpStatusCode.Found, "redirect") }
            }
        }
        val client = createClient { followRedirects = false }
        val success = client.get("/success")
        val failure = client.get("/failure")
        val redirect = client.get("/redirect")

        assertSame(success, success.expectSuccess())
        assertSame(failure, failure.expectFailure())
        assertSame(redirect, redirect.expectRedirect())
        assertFailsWith<AssertionError> { val _ = failure.expectSuccess() }
        assertFailsWith<AssertionError> { val _ = success.expectFailure() }
        assertFailsWith<AssertionError> { val _ = success.expectRedirect() }
    }
}
