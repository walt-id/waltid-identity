package id.walt.wallet2.mobile

import id.walt.errors.ClientStateConflictException
import id.walt.wallet2.handlers.PresentationReviewChangedException
import id.walt.wallet2.handlers.WalletSigningKeyUnavailableException
import id.walt.webdatafetching.DataFetchingException
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetchingConfiguration
import id.walt.webdatafetching.config.RequestConfiguration
import id.walt.webdatafetching.ssrf.BlockedAddressException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class WalletFailureTest {
    @Test
    fun configuredFetchRejectionsRetainOnlyTheStatusAndCancellationStillEscapes() = runTest {
        val host = "issuer.example"
        val path = "private-request"
        val responseBody = "private response"
        val client = HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/cancel") throw CancellationException("cancelled")
            respond(responseBody, HttpStatusCode.Forbidden)
        })
        val config = WebDataFetchingConfiguration(request = RequestConfiguration(expectSuccess = true))
        WebDataFetcher.wrapping(client, "wallet-failure", config).use { fetcher ->
            val rejected = assertFailsWith<DataFetchingException> { fetcher.rawFetch("https://$host/$path") }
            assertEquals(403, rejected.statusCode)
            assertEquals(WalletFailure.remoteResponse, WalletFailure.classify(rejected))
            val trace = rejected.stackTraceToString()
            assertFalse(host in trace)
            assertFalse(path in trace)
            assertFalse(responseBody in trace)
            assertFailsWith<CancellationException> { fetcher.fetch<String>("https://$host/cancel") }
        }
    }

    @Test
    fun callersCanDistinguishTimeoutAndRejectionWithoutReadingDiagnostics() = runTest {
        val diagnostic = "private issuer diagnostic"
        val failures = mapOf(
            CancellationException(diagnostic) to WalletFailure.cancelled,
            IllegalStateException(diagnostic) to WalletFailure.internalFailure,
            WalletSigningKeyUnavailableException(diagnostic) to WalletFailure.invalidInput,
            ClientStateConflictException(diagnostic) to WalletFailure.invalidInput,
            PresentationReviewChangedException() to WalletFailure.presentationReviewChanged,
            HttpRequestTimeoutException("https://issuer.example", 2000L) to WalletFailure.timeout,
            DataFetchingException(diagnostic, IOException(diagnostic)) to WalletFailure.network,
            DataFetchingException(diagnostic, BlockedAddressException(diagnostic)) to WalletFailure.invalidInput,
        )
        for ((cause, expected) in failures) {
            val classified = WalletFailure.classify(cause)
            assertEquals(expected, classified)
            assertFalse(diagnostic in classified.userMessage)
        }
        HttpClient(MockEngine { respond(diagnostic, HttpStatusCode.BadRequest) }) { expectSuccess = true }.use { client ->
            val rejected = assertFailsWith<ClientRequestException> { client.get("https://issuer.example") }
            assertEquals(WalletFailure.remoteResponse, WalletFailure.classify(rejected))
            assertEquals(WalletFailure.remoteResponse, WalletFailure.classify(DataFetchingException(diagnostic, rejected)))
        }
    }
}
