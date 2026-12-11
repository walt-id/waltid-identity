package id.walt.webdatafetching

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse

class BoundedDocumentSessionTest {
    @Test
    fun preservesRetryableHttpStatusWithoutReadingTheErrorBody() = runTest {
        for (status in listOf(HttpStatusCode.ServiceUnavailable, HttpStatusCode.TooManyRequests, HttpStatusCode.NotFound)) {
            HttpClient(MockEngine { respond("private upstream error", status) }).use { client ->
                BoundedDocumentSession(client).use { documents ->
                    val failure = withContext(Dispatchers.Default) {
                        assertFailsWith<IllegalArgumentException> { documents.read("https://example.com/schema") }
                    }
                    if (status == HttpStatusCode.NotFound) {
                        assertIs<IllegalArgumentException>(failure.cause)
                        assertFalse(generateSequence<Throwable>(failure) { it.cause }.any { it is ResponseException })
                    } else {
                        val response = assertIs<ResponseException>(failure.cause)
                        assertEquals(status, response.response.status)
                        check("private upstream error" !in response.message.orEmpty())
                    }
                }
            }
        }
    }
}
