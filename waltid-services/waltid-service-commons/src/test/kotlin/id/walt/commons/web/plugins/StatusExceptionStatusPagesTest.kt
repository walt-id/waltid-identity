package id.walt.commons.web.plugins

import id.walt.commons.web.ConflictException
import id.walt.commons.web.DuplicateTargetException
import id.walt.commons.web.WebException
import id.walt.errors.StatusException
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.NotFoundException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class StatusExceptionStatusPagesTest {

    @Test
    fun `diagnostic preserves origin without provider messages or nested exceptions`() {
        val original = IllegalStateException("private detail", IllegalArgumentException("private cause"))
        original.addSuppressed(Exception("private rollback detail"))

        val diagnostic = original.diagnosticForLogging()

        assertEquals(original.javaClass.name, diagnostic.message)
        assertEquals(original.stackTrace.toList(), diagnostic.stackTrace.toList())
        assertEquals(null, diagnostic.cause)
        assertEquals(0, diagnostic.suppressed.size)
    }

    @Test
    fun `a rejected request keeps its client detail out of the correlated log entry`() {
        val detail = "Unknown target private-target"
        val rejection = WebException(404, detail)
        val status = statusCodeForException(rejection)

        assertEquals(detail, exceptionMap(rejection, status, "error-1")["message"]?.jsonPrimitive?.content)
        assertEquals(
            "Request rejected with 404, errorId=error-1: WebException: Not Found",
            rejection.rejectionForLogging(status, "error-1"),
        )
    }

    @Test
    fun `reflected error context is serialized as JSON data rather than HTML`() = testApplication {
        val input = "<img src=a onerror=alert(1)>\"\\\n"
        application {
            install(ContentNegotiation) { json() }
            configureStatusPages()
            routing { get("/missing") { throw NotFoundException("Not found: $input") } }
        }
        val response = client.get("/missing")
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
        assertEquals("Not found: $input", Json.parseToJsonElement(response.bodyAsText()).jsonObject["message"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a library status exception is answered with its own status`() {
        assertEquals(HttpStatusCode.NotFound, statusCodeForException(StatusException(404, "not here")))
        assertEquals(HttpStatusCode.Conflict, statusCodeForException(object : StatusException(409, "taken") {}))
    }

    @Test
    fun `web exceptions are answered with their own status`() {
        assertEquals(HttpStatusCode.PaymentRequired, statusCodeForException(WebException(402, "pay")))
        assertEquals(HttpStatusCode.Conflict, statusCodeForException(ConflictException("taken")))
        assertEquals(HttpStatusCode.Conflict, statusCodeForException(DuplicateTargetException(target = "a.b")))
    }

    @Test
    fun `a status error that is also an illegal argument keeps its own status`() {
        class NotFoundArgument : IllegalArgumentException("no such entry"), id.walt.errors.HttpStatusError {
            override val status = 404
        }
        assertEquals(HttpStatusCode.NotFound, statusCodeForException(NotFoundArgument()))
    }

    @Test
    fun `a malformed content type header is a bad request`() {
        assertEquals(HttpStatusCode.BadRequest, statusCodeForException(BadContentTypeFormatException(";")))
    }
}
