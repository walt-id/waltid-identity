package id.walt.webdatafetching

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.http.parametersOf
import kotlinx.browser.window
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class BrowserRedirectPolicyTest {
    @Test
    fun walletPostStopsAtAnOpaqueRedirect() = runTest {
        WebDataFetcher(WebDataFetcherId.OPENID4VP_WALLET_POST_TOKEN).use { fetcher ->
            val response = fetcher.sendForm("${window.location.origin}/issuer-redirect", parametersOf("error", "access_denied"))
            assertEquals(0, response.status.value)
        }
    }

    @Test
    fun refusesOpaqueRedirectFromBrowserFetch() = runTest {
        val origin = window.location.origin
        WebDataFetcher(WebDataFetcherId.JWKS_KEY_PROVIDER).use { fetcher ->
            assertEquals(HttpStatusCode.OK, fetcher.httpClient.get("$origin/context.html").status)
            val failure = assertFails { fetcher.httpClient.get("$origin/issuer-redirect") }
            assertTrue(generateSequence(failure) { it.cause }.any { "opaque HTTP response" in it.message.orEmpty() })
        }
    }
}
