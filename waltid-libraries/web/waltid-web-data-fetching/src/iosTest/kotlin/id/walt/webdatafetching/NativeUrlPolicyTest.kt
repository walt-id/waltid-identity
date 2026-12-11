package id.walt.webdatafetching

import id.walt.webdatafetching.config.AllowList
import id.walt.webdatafetching.config.url.UrlConfiguration
import id.walt.webdatafetching.config.url.UrlNotAllowedException
import io.ktor.client.request.get
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

class NativeUrlPolicyTest {
    @Test
    fun darwinClientAppliesAnUpdatedUrlPolicyBeforeSending() = runTest {
        val id = "ios-url-policy"
        WebDataFetcher(id).use { fetcher ->
            try {
                val policy = UrlConfiguration(hosts = AllowList(whitelist = listOf("issuer.example")))
                WebDataFetcherManager.appendConfiguration(id, WebDataFetchingConfiguration(url = policy))
                assertFailsWith<UrlNotAllowedException> { fetcher.httpClient.get("https://other.invalid/keys") }
            } finally {
                WebDataFetcherManager.appendConfiguration(id, WebDataFetchingConfiguration.Default)
            }
        }
    }
}
