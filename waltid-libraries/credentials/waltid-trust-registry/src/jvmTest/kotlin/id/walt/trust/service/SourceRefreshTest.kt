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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
        assertTrue(service.loadSourceFromContent(SOURCE, content, URL, options).success)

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
        val admission = service.listSources().toList().single().metadata[DefaultTrustRegistryService.ADMISSION_SHA256_METADATA_KEY]
        assertEquals(64, admission?.length, "a load records the settings it was admitted under")
    }

    @Test
    fun `a refresh decides against the list stored when it writes, not when it started`() = runTest {
        val delegate = InMemoryTrustStore()
        assertTrue(DefaultTrustRegistryService(delegate).loadSourceFromContent(SOURCE, lote(sequence = 1, entity = "first"), URL, options).success)
        // Another refresh stores sequence 3 after this one parsed sequence 2, just before it writes.
        val racing = object : TrustStore by delegate {
            var raced = false
            override suspend fun replaceSourceDataIf(
                source: TrustSource,
                entities: List<TrustedEntity>,
                services: List<TrustedService>,
                identities: List<ServiceIdentity>,
                accept: (stored: TrustSource?) -> Boolean
            ): Boolean {
                if (!raced) {
                    raced = true
                    val other = DefaultTrustRegistryService(delegate)
                        .refreshSourceFromFetchedContent(SOURCE, lote(sequence = 3, entity = "newest"), URL, options, skipUnchanged = false)
                    assertTrue(other.success, "the other refresh: $other")
                }
                return delegate.replaceSourceDataIf(source, entities, services, identities, accept)
            }
        }

        val result = DefaultTrustRegistryService(racing)
            .refreshSourceFromFetchedContent(SOURCE, lote(sequence = 2, entity = "older"), URL, options, skipUnchanged = false)

        assertEquals(SourceLoadErrorCode.SOURCE_NOT_NEWER, result.errorCode, "$result")
        assertEquals("3", delegate.getSource(SOURCE)?.sequenceNumber)
        assertEquals(listOf("newest"), entityNames(DefaultTrustRegistryService(delegate)))
    }

    @Test
    fun `concurrent refreshes leave the newest list stored`() = runTest {
        val store = InMemoryTrustStore()
        val service = DefaultTrustRegistryService(store)
        assertTrue(service.loadSourceFromContent(SOURCE, lote(sequence = 0, entity = "e0"), URL, options).success)

        withContext(Dispatchers.Default) {
            (1..20).shuffled().map { sequence ->
                async { service.refreshSourceFromFetchedContent(SOURCE, lote(sequence, "e$sequence"), URL, options, skipUnchanged = false) }
            }.awaitAll()
        }

        assertEquals("20", store.getSource(SOURCE)?.sequenceNumber)
        assertEquals(listOf("e20"), entityNames(service))
    }

    @Test
    fun `identical content is admitted again under another policy or other trusted signers`() = runTest {
        val store = CountingStore()
        val service = DefaultTrustRegistryService(store)
        val content = lote(sequence = 3, entity = "same")
        assertTrue(service.loadSourceFromContent(SOURCE, content, URL, options).success)

        val stricter = service.refreshSourceFromFetchedContent(
            SOURCE, content, URL, SourceLoadOptions(SourceAcceptancePolicy.REQUIRE_AUTHENTICATED), skipUnchanged = true
        )
        assertFalse(stricter.success || stricter.unchanged, "an unsigned list must not pass a stricter policy as unchanged: $stricter")
        assertEquals(SourceLoadErrorCode.SOURCE_NOT_ACCEPTED, stricter.errorCode)

        val pinned = options.copy(trustedSignerCertificates = listOf("pin-a", "pin-b"))
        val repinned = service.refreshSourceFromFetchedContent(SOURCE, content, URL, pinned, skipUnchanged = true)
        assertTrue(repinned.success && !repinned.unchanged, "other trusted signers are admitted again: $repinned")
        assertEquals(2, store.replacements)

        val reordered = service.refreshSourceFromFetchedContent(
            SOURCE, content, URL, options.copy(trustedSignerCertificates = listOf("pin-b", "pin-a")), skipUnchanged = true
        )
        assertTrue(reordered.unchanged, "the same signers in another order are the same settings: $reordered")
        assertEquals(2, store.replacements)
    }

    @Test
    fun `a source stored without content and admission hashes is admitted again`() = runTest {
        val store = CountingStore()
        val service = DefaultTrustRegistryService(store)
        val content = lote(sequence = 3, entity = "legacy")
        assertTrue(service.loadSourceFromContent(SOURCE, content, URL, options).success)
        val loaded = requireNotNull(store.getSource(SOURCE))
        store.upsertSource(
            loaded.copy(
                metadata = loaded.metadata - DefaultTrustRegistryService.CONTENT_SHA256_METADATA_KEY -
                    DefaultTrustRegistryService.ADMISSION_SHA256_METADATA_KEY
            )
        )

        val result = service.refreshSourceFromFetchedContent(SOURCE, content, URL, options, skipUnchanged = true)

        assertTrue(result.success && !result.unchanged, "$result")
        assertEquals(2, store.replacements)
        val metadata = store.getSource(SOURCE)?.metadata.orEmpty()
        assertNotNull(metadata[DefaultTrustRegistryService.CONTENT_SHA256_METADATA_KEY])
        assertNotNull(metadata[DefaultTrustRegistryService.ADMISSION_SHA256_METADATA_KEY])
    }

    @Test
    fun `a refresh stores nothing when the source it was started for was replaced`() = runTest {
        val store = CountingStore()
        val service = DefaultTrustRegistryService(store)
        assertTrue(service.loadSourceFromContent(SOURCE, lote(sequence = 1, entity = "first"), URL, options).success)
        val readBeforeRefresh = requireNotNull(store.getSource(SOURCE))
        // An operator loads the source again, here with other trusted signers.
        val operatorOptions = options.copy(trustedSignerCertificates = listOf("operator-pin"))
        assertTrue(service.loadSourceFromContent(SOURCE, lote(sequence = 1, entity = "operator"), URL, operatorOptions).success)

        val result = service.refreshSourceFromFetchedContent(
            SOURCE, lote(sequence = 2, entity = "refreshed"), URL, options, skipUnchanged = true, replacing = readBeforeRefresh
        )

        assertEquals(SourceLoadErrorCode.SOURCE_CHANGED, result.errorCode, "$result")
        assertEquals(listOf("operator"), entityNames(service))
        val current = requireNotNull(store.getSource(SOURCE))
        val refreshed = service.refreshSourceFromFetchedContent(
            SOURCE, lote(sequence = 2, entity = "refreshed"), URL, operatorOptions, skipUnchanged = true, replacing = current
        )
        assertTrue(refreshed.success, "a refresh of the source as it is stores: $refreshed")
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
        val served = AtomicReference(lote(sequence = 1, entity = "first"))
        val fetches = AtomicInteger()
        withPublisher(mapOf("/list.json" to { fetches.incrementAndGet(); served.get() })) { base ->
            val url = "$base/list.json"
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
        }
    }

    @Test
    fun `a rejected refresh or load from another URL leaves the registration of the last good one`() = runTest {
        val goodFetches = AtomicInteger()
        val good = AtomicReference(lote(sequence = 5, entity = "good"))
        withPublisher(
            mapOf(
                "/good.json" to { goodFetches.incrementAndGet(); good.get() },
                "/older.json" to { lote(sequence = 4, entity = "older") },
                "/unsigned.json" to { lote(sequence = 7, entity = "unsigned") },
            )
        ) { base ->
            val service = DefaultTrustRegistryService(InMemoryTrustStore())
            assertTrue(service.loadSourceFromUrl(SOURCE, "$base/good.json", options).success)

            val refused = service.refreshSourceFromUrl(SOURCE, "$base/older.json", options)
            assertEquals(SourceLoadErrorCode.SOURCE_NOT_NEWER, refused.errorCode, "$refused")
            val rejected = service.loadSourceFromUrl(
                SOURCE, "$base/unsigned.json", SourceLoadOptions(SourceAcceptancePolicy.REQUIRE_AUTHENTICATED)
            )
            assertEquals(SourceLoadErrorCode.SOURCE_NOT_ACCEPTED, rejected.errorCode, "$rejected")

            good.set(lote(sequence = 6, entity = "good-again"))
            val refreshed = service.refreshSource(SOURCE)
            assertTrue(refreshed.success, "refreshSource uses the URL of the last good load: $refreshed")
            assertEquals(2, goodFetches.get())
            assertEquals(listOf("good-again"), entityNames(service))
        }
    }

    /** Serves each path's body from loopback for [block], which gets the base URL. */
    private suspend fun withPublisher(bodies: Map<String, () -> String>, block: suspend (base: String) -> Unit) {
        val previousLoopbackExplicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        val previousLoopback = PrivateNetworkGuardSettings.allowLoopback
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            bodies.forEach { (path, body) ->
                createContext(path) { exchange ->
                    val bytes = body().encodeToByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
            start()
        }
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            block("http://127.0.0.1:${server.address.port}")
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

    /** Counts writes of a source's content, unconditional or conditional. */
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

        override suspend fun replaceSourceDataIf(
            source: TrustSource,
            entities: List<TrustedEntity>,
            services: List<TrustedService>,
            identities: List<ServiceIdentity>,
            accept: (stored: TrustSource?) -> Boolean
        ): Boolean = delegate.replaceSourceDataIf(source, entities, services, identities, accept).also { if (it) replacements++ }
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
