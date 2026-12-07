package id.waltid.openid4vci.wallet.offer

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.statement.HttpResponsePipeline
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class CredentialOfferResolverTest {
    @Test
    fun discoveryErrorsOmitSensitiveInputAndCauses() = runTest {
        val client = HttpClient(MockEngine) {
            expectSuccess = true
            engine { addHandler { request ->
                when (request.url.encodedPath) {
                    "/fetch" -> error("private-transport")
                    "/reject" -> respond("private-rejection", HttpStatusCode(403, "private-reason"))
                    else -> respond("""{"pre-authorized_code":"private-body","credential_issuer":""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            } }
            install(ContentNegotiation) { json() }
        }
        try {
            val resolver = CredentialOfferResolver(client)
            val failures = listOf(
                "https://issuer.example:invalid/private-reference" to "URI",
                "https://issuer.example/fetch?private-reference" to "fetch",
                "https://issuer.example/reject?private-reference" to "403",
                "https://issuer.example/malformed?private-reference" to "parse",
            ).map { (url, category) ->
                category to assertFailsWith<Exception> { resolver.resolveCredentialOfferUri(url) }
            }
            for ((category, failure) in failures) {
                assertContains(failure.message.orEmpty(), category)
                assertFalse("private-" in failure.stackTraceToString())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun transportTimeoutDoesNotCancelTheCaller() = runTest {
        val client = HttpClient(MockEngine) {
            engine { addHandler { withTimeout(0) { awaitCancellation() } } }
        }
        try {
            val failure = assertFailsWith<Exception> {
                CredentialOfferResolver(client).resolveCredentialOfferUri("https://issuer.example/private-reference")
            }
            assertFalse(failure is CancellationException)
            assertContains(failure.message.orEmpty(), "fetch")
        } finally {
            client.close()
        }
    }

    @Test
    fun cancelFetch() = checkCancellation(duringFetch = true)

    @Test
    fun cancelDecode() = checkCancellation(duringFetch = false)

    private fun checkCancellation(duringFetch: Boolean) = runTest {
        val entered = CompletableDeferred<Unit>()
        suspend fun pause(): Nothing {
            entered.complete(Unit)
            awaitCancellation()
        }
        val client = HttpClient(MockEngine) {
            engine { addHandler { if (duringFetch) pause() else respond("{}") } }
        }
        var decodeAttempts = 0
        client.responsePipeline.intercept(HttpResponsePipeline.Transform) { if (++decodeAttempts == 1) pause() }
        try {
            // Observe what the resolver threw before a cancelled Job can mask a wrapped failure.
            val observed = CompletableDeferred<Throwable>()
            val parent = launch {
                val failure = assertFailsWith<Exception> {
                    CredentialOfferResolver(client).resolveCredentialOfferUri("https://issuer.example/private-reference")
                }
                observed.complete(failure)
            }
            entered.await()
            parent.cancelAndJoin()
            assertIs<CancellationException>(observed.await())
            assertEquals(if (duringFetch) 0 else 1, decodeAttempts)
        } finally {
            client.close()
        }
    }
}
