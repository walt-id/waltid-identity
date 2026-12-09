package id.walt.webdatafetching

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.browser.window
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class BrowserRedirectPolicyTest {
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
