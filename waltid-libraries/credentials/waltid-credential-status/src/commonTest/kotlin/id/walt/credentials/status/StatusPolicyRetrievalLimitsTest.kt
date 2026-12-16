package id.walt.credentials.status

import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.policies2.vc.policies.status.expansion.BitstringStatusListExpansionAlgorithm
import id.walt.policies2.vc.policies.status.expansion.RevocationList2020ExpansionAlgorithm
import id.walt.policies2.vc.policies.status.expansion.StatusList2021ExpansionAlgorithm
import id.walt.policies2.vc.policies.status.expansion.TokenStatusListExpansionAlgorithm
import id.walt.statuslist.codec.BitstringStatusListCodec
import id.walt.statuslist.codec.RevocationList2020Codec
import id.walt.statuslist.codec.StatusList2021Codec
import id.walt.statuslist.compression.StatusListSizeLimitException
import id.walt.statuslist.codec.TokenStatusListCodec
import id.walt.statuslist.model.IndexedStatus
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

class StatusPolicyRetrievalLimitsTest {
    @Test
    fun responseLimitAcceptsTheBoundaryAndRejectsTheNextByteWithAndWithoutContentLength() = runTest {
        for (size in listOf(8, 9)) for (declared in listOf(false, true)) {
            HttpClient(MockEngine {
                respond("x".repeat(size), headers = Headers.build {
                    if (declared) append(HttpHeaders.ContentLength, size.toString())
                })
            }).use { client ->
                CredentialFetcher(client, { Clock.System.now() }, CredentialStatusLimits(maxResponseBytes = 8)).use { fetcher ->
                    val result = fetcher.fetch("https://status.example/list")
                    assertEquals(size == 8, result.isSuccess, result.exceptionOrNull()?.message)
                    if (size == 9) assertEquals(CheckFailure.Reason.RESOURCE_LIMIT,
                        assertIs<CredentialStatusException>(result.exceptionOrNull()).reason)
                }
            }
        }
    }

    @Test
    fun policyCacheHonorsBothListAndByteBudgets() = runTest {
        for (limits in listOf(
            CredentialStatusLimits(maxResponseBytes = 8, maxCachedBytes = 16, maxCachedLists = 1),
            CredentialStatusLimits(maxResponseBytes = 8, maxCachedBytes = 8, maxCachedLists = 2),
        )) {
            var requests = 0
            HttpClient(MockEngine {
                requests++
                respond("12345678", headers = Headers.build { append(HttpHeaders.CacheControl, "max-age=60") })
            }).use { client ->
                CredentialFetcher(client, { Clock.System.now() }, limits).use { fetcher ->
                    fetcher.fetch("https://status.example/a").getOrThrow()
                    fetcher.fetch("https://status.example/a").getOrThrow()
                    assertEquals(1, requests)
                    fetcher.fetch("https://status.example/b").getOrThrow()
                    fetcher.fetch("https://status.example/a").getOrThrow()
                    assertEquals(3, requests)
                }
            }
        }
    }

    @Test
    fun everyExpansionAlgorithmBoundsTheDecompressedBytes() = runTest {
        val entries = listOf(IndexedStatus(0, 1u))
        for ((codec, algorithm) in listOf(
            TokenStatusListCodec to { max: Int -> TokenStatusListExpansionAlgorithm(maxExpandedBytes = max) },
            BitstringStatusListCodec to { max: Int -> BitstringStatusListExpansionAlgorithm(maxExpandedBytes = max) },
            StatusList2021Codec to { max: Int -> StatusList2021ExpansionAlgorithm(max) },
            RevocationList2020Codec to { max: Int -> RevocationList2020ExpansionAlgorithm(max) },
        )) {
            val encoded = codec.encode(entries, 1, 16)
            assertEquals(16, algorithm(16).invoke(encoded).size)
            val failure = try { algorithm(15).invoke(encoded); null } catch (error: StatusListSizeLimitException) { error }
            assertIs<StatusListSizeLimitException>(failure)
        }
    }

    @Test
    fun insecureRemoteEndpointsAndRedirectsAreRejectedAndCredentialsAreNeverForwarded() = runTest {
        var requests = 0
        HttpClient(MockEngine { request ->
            requests++
            assertNull(request.headers[HttpHeaders.Authorization])
            assertNull(request.headers[HttpHeaders.Cookie])
            respond("", HttpStatusCode.Found, Headers.build { append(HttpHeaders.Location, "http://status.example/list") })
        }) {
            followRedirects = true
            defaultRequest { header(HttpHeaders.Authorization, "Bearer private"); header(HttpHeaders.Cookie, "private=1") }
        }.use { client ->
            CredentialFetcher(client).use { fetcher ->
                assertTrue(fetcher.fetch("http://status.example/list").isFailure)
                assertTrue(fetcher.fetch("https://user:password@status.example/list").isFailure)
                assertEquals(0, requests)
                assertTrue(fetcher.fetch("https://status.example/list").isFailure)
                assertEquals(1, requests, "A redirect must not start another request")
            }
        }
    }

    @Test
    fun localHttpRequiresExplicitLoopbackTestConfiguration() = runTest {
        val previous = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        var requests = 0
        try {
            HttpClient(MockEngine { requests++; respond("list") }).use { client ->
                CredentialFetcher(client).use { fetcher ->
                    PrivateNetworkGuardSettings.allowLoopback = false
                    assertTrue(fetcher.fetch("http://127.0.0.1/list").isFailure)
                    assertEquals(0, requests)
                    PrivateNetworkGuardSettings.allowLoopback = true
                    for (host in listOf("127.0.0.1", "enterprise.localhost", "tenant.enterprise.localhost")) {
                        assertTrue(fetcher.fetch("http://$host/list").isSuccess)
                    }
                    assertEquals(3, requests)
                    assertTrue(fetcher.fetch("http://status.example/list").isFailure)
                    assertTrue(fetcher.fetch("http://localhost.status.example/list").isFailure)
                    assertEquals(3, requests)
                }
            }
        } finally {
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }
}
