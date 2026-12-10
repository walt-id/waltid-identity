package id.walt.trust.service

import com.sun.net.httpserver.HttpServer
import id.walt.trust.model.ServiceIdentity
import id.walt.trust.model.SourceAcceptancePolicy
import id.walt.trust.model.SourceFamily
import id.walt.trust.model.SourceLoadErrorCode
import id.walt.trust.model.SourceLoadOptions
import id.walt.trust.model.TrustSource
import id.walt.trust.model.TrustedEntity
import id.walt.trust.model.TrustedService
import id.walt.trust.store.InMemoryTrustStore
import id.walt.trust.store.TrustStore
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** WAL-1807: a refresh replaces a source only with a list at least as new, and can skip unchanged content. */
class SourceRefreshTest {

    private val options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED)

    @Test
    fun `a refresh replaces the stored list with a newer one`() = runTest {
        val store = CountingStore()
        val service = DefaultTrustRegistryService(store)
        assertTrue(service.loadSourceFromContent(SOURCE, lote(sequence = 1, entity = "first"), options = options).success)

        val result = service.refreshSourceFromFetchedContent(SOURCE, lote(sequence = 2, entity = "second"), URL, options, skipUnchanged = true)

        assertTrue(result.success, "refresh failed: $result")
        assertFalse(result.unchanged)
        assertEquals("2", store.getSource(SOURCE)?.sequenceNumber)
        assertEquals(listOf("second"), entityNames(service))
    }

    @Test
    fun `a refresh refuses an older list and keeps the stored one`() = runTest {
        val store = CountingStore()
        val service = DefaultTrustRegistryService(store)
        assertTrue(service.loadSourceFromContent(SOURCE, lote(sequence = 5, entity = "current"), options = options).success)

        val result = service.refreshSourceFromFetchedContent(SOURCE, lote(sequence = 4, entity = "rolled-back"), URL, options, skipUnchanged = false)

        assertFalse(result.success)
        assertEquals(SourceLoadErrorCode.SOURCE_NOT_NEWER, result.errorCode)
        assertEquals(1, store.replacements, "the older list must not be stored")
        assertEquals("5", store.getSource(SOURCE)?.sequenceNumber)
        assertEquals(listOf("current"), entityNames(service))
    }

    @Test
    fun `an explicit load still replaces the source with an older list`() = runTest {
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        assertTrue(service.loadSourceFromContent(SOURCE, lote(sequence = 5, entity = "current"), options = options).success)

        val result = service.loadSourceFromContent(SOURCE, lote(sequence = 4, entity = "chosen"), options = options)

        assertTrue(result.success, "an operator's explicit load is not guarded: $result")
        assertEquals(listOf("chosen"), entityNames(service))
    }

    @Test
    fun `unchanged content is skipped only when the caller asks`() = runTest {
        val store = CountingStore()
        val service = DefaultTrustRegistryService(store)
        val content = lote(sequence = 3, entity = "same")
        assertTrue(service.loadSourceFromContent(SOURCE, content, options = options).success)

        val skipped = service.refreshSourceFromFetchedContent(SOURCE, content, URL, options, skipUnchanged = true)
        assertTrue(skipped.success && skipped.unchanged, "identical content should be skipped: $skipped")
        assertEquals(1, store.replacements)

        val reloaded = service.refreshSourceFromFetchedContent(SOURCE, content, URL, options, skipUnchanged = false)
        assertTrue(reloaded.success && !reloaded.unchanged, "without skipUnchanged the content is loaded again: $reloaded")
        assertEquals(2, store.replacements)
    }

    @Test
    fun `a load records the hash of its content`() = runTest {
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        assertTrue(service.loadSourceFromContent(SOURCE, lote(sequence = 1, entity = "a"), options = options).success)
        val first = service.listSources().toList().single().metadata[DefaultTrustRegistryService.CONTENT_SHA256_METADATA_KEY]

        assertTrue(service.loadSourceFromContent(SOURCE, lote(sequence = 1, entity = "b"), options = options).success)
        val second = service.listSources().toList().single().metadata[DefaultTrustRegistryService.CONTENT_SHA256_METADATA_KEY]

        assertNotNull(first)
        assertEquals(64, first.length)
        assertTrue(first != second, "different content must give a different hash")
    }

    @Test
    fun `lists are ordered by sequence number, then by issue date`() {
        fun source(sequence: String?, issued: String?) = TrustSource(
            sourceId = SOURCE,
            sourceFamily = SourceFamily.LOTE,
            displayName = SOURCE,
            sequenceNumber = sequence,
            issueDate = issued?.let(Instant::parse)
        )
        val older = DefaultTrustRegistryService.Companion::isOlder
        assertTrue(older(source("9", null), source("10", null)), "sequence numbers compare as numbers")
        assertFalse(older(source("10", "2025-01-01T00:00:00Z"), source("10", "2026-01-01T00:00:00Z")), "an equal sequence is not older")
        assertFalse(older(source("11", "2025-01-01T00:00:00Z"), source("10", "2026-01-01T00:00:00Z")), "the sequence number wins over the date")
        assertTrue(older(source(null, "2025-01-01T00:00:00Z"), source("10", "2026-01-01T00:00:00Z")), "without both sequence numbers the issue date decides")
        assertFalse(older(source(null, null), source("10", "2026-01-01T00:00:00Z")), "lists that cannot be ordered are not older")
    }

    @Test
    fun `refreshSourceFromUrl fetches, skips an unchanged list and loads a newer one`() = runTest {
        val previousLoopbackExplicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        val previousLoopback = PrivateNetworkGuardSettings.allowLoopback
        val served = AtomicReference(lote(sequence = 1, entity = "first"))
        val fetches = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/list.json") { exchange ->
                fetches.incrementAndGet()
                val body = served.get().encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val url = "http://127.0.0.1:${server.address.port}/list.json"
            val store = CountingStore()
            val service = DefaultTrustRegistryService(store)
            assertTrue(service.loadSourceFromUrl(SOURCE, url, options).success)

            val unchanged = service.refreshSourceFromUrl(SOURCE, url, options, skipUnchanged = true)
            assertTrue(unchanged.success && unchanged.unchanged, "unchanged list: $unchanged")
            assertEquals(1, store.replacements)

            served.set(lote(sequence = 2, entity = "second"))
            val newer = service.refreshSourceFromUrl(SOURCE, url, options, skipUnchanged = true)
            assertTrue(newer.success && !newer.unchanged, "newer list: $newer")
            assertEquals(listOf("second"), entityNames(service))
            assertEquals(3, fetches.get())
            assertNull(newer.errorCode)
        } finally {
            server.stop(0)
            if (previousLoopbackExplicit) {
                PrivateNetworkGuardSettings.allowLoopback = previousLoopback
            } else {
                PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
            }
        }
    }

    private suspend fun entityNames(service: DefaultTrustRegistryService) =
        service.listTrustedEntities().toList().map { it.legalName }

    /** Counts [replaceSourceData] calls, which is how a source's content is stored. */
    private class CountingStore(private val delegate: InMemoryTrustStore = InMemoryTrustStore()) : TrustStore by delegate {
        var replacements = 0

        override suspend fun replaceSourceData(
            source: TrustSource,
            entities: List<TrustedEntity>,
            services: List<TrustedService>,
            identities: List<ServiceIdentity>
        ) {
            replacements++
            delegate.replaceSourceData(source, entities, services, identities)
        }
    }

    private companion object {
        const val SOURCE = "refresh-test"
        const val URL = "https://trust.example.org/list.json"

        fun lote(sequence: Int, entity: String): String = """
            {
              "LoTE": {
                "ListAndSchemeInformation": {
                  "LoTEVersionIdentifier": 1,
                  "LoTESequenceNumber": $sequence,
                  "LoTEType": "https://trust.example.org/ns/lote-type/issuer-list",
                  "SchemeOperatorName": [{"lang": "en", "value": "Example Trust Scheme Operator"}],
                  "SchemeTerritory": "US",
                  "ListIssueDateTime": "2026-01-01T00:00:00Z",
                  "NextUpdate": "2099-01-01T00:00:00Z"
                },
                "TrustedEntitiesList": [
                  {
                    "TrustedEntityInformation": {
                      "TEName": [{"lang": "en", "value": "$entity"}],
                      "TEAddress": {
                        "TEPostalAddress": [{"lang": "en", "StreetAddress": "1 Example Street", "Locality": "Example City", "Country": "US"}],
                        "TEElectronicAddress": [{"lang": "en", "uriValue": "mailto:trust@example.org"}]
                      },
                      "TEInformationURI": [{"lang": "en", "uriValue": "https://trust.example.org/ListOfTrustedEntities/$entity"}]
                    },
                    "TrustedEntityServices": [
                      {
                        "ServiceInformation": {
                          "ServiceName": [{"lang": "en", "value": "Credential Issuance"}],
                          "ServiceDigitalIdentity": {
                            "PublicKeyValues": [{"kty":"EC","crv":"P-256","x":"tR18QswxSXP7FHeSosEv_QrwG0WSav0cCfHFzX4_CGU","y":"OB5i8e_3dDnk6mP6GmSNI4fYfktLRriBBkFLXCCJQJM"}]
                          },
                          "ServiceTypeIdentifier": "https://trust.example.org/ns/svc-type/issuer/credential-issuance",
                          "ServiceStatus": "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
                          "StatusStartingTime": "2026-01-01T00:00:00Z"
                        }
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
    }
}
