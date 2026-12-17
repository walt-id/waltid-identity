package id.walt.trust.service

import id.walt.trust.TestCertificates
import id.walt.trust.model.AuthenticityState
import id.walt.trust.model.SourceAcceptancePolicy
import id.walt.trust.model.SourceFamily
import id.walt.trust.model.SourceLoadErrorCode
import id.walt.trust.model.SourceLoadOptions
import id.walt.trust.model.TrustListFormat
import id.walt.trust.parser.LoteFixtures
import id.walt.trust.parser.TslFixtures
import id.walt.trust.signature.XmlDsigTestSigner
import id.walt.trust.store.InMemoryTrustStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Only the public endpoints require RUN_NETWORK_TESTS=true. */
@ResourceLock(Resources.GLOBAL)
class LoadFromUrlIntegrationTest {

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_NETWORK_TESTS", matches = "true")
    fun `load Austrian TSL from URL with signature validation`() = runBlocking {
        val store = InMemoryTrustStore()
        val service = DefaultTrustRegistryService(store)

        val result = service.loadSourceFromUrl(
            sourceId = "at-tsl",
            url = "https://www.signatur.rtr.at/vertrauensliste.xml",
            options = SourceLoadOptions(acceptancePolicy = SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE)
        )

        println("=== Austrian TSL Load Result ===")
        println("Success: ${result.success}")
        println("Entities: ${result.entitiesLoaded}")
        println("Services: ${result.servicesLoaded}")
        println("Identities: ${result.identitiesLoaded}")
        result.error?.let { println("Error: $it") }

        assertTrue(result.success, "Should successfully load Austrian TSL: ${result.error}")
        assertTrue(result.entitiesLoaded > 0, "Should have entities")
        assertTrue(result.servicesLoaded > 0, "Should have services")

        // Check source metadata
        val sources = service.listSources().toList()
        val atSource = sources.find { it.sourceId == "at-tsl" }
        assertNotNull(atSource)
        assertEquals("AT", atSource.territory)
        assertEquals(SourceFamily.TSL, atSource.sourceFamily)
        assertEquals(AuthenticityState.INTEGRITY_VERIFIED, atSource.assurance.authenticityState, "Signature should be validated")

        println("Territory: ${atSource.territory}")
        println("Authenticity: ${atSource.assurance.authenticityState}")
        println("Freshness: ${atSource.freshnessState}")

        // List some entities
        val entities = service.listTrustedEntities().toList()
        println("\n=== Sample Entities ===")
        entities.take(5).forEach { entity ->
            println("  - ${entity.legalName} (${entity.entityType})")
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_NETWORK_TESTS", matches = "true")
    fun `load Italian TSL from URL with signature validation`() = runBlocking {
        val store = InMemoryTrustStore()
        val service = DefaultTrustRegistryService(store)

        val result = service.loadSourceFromUrl(
            sourceId = "it-tsl",
            url = "https://eidas.agid.gov.it/TL/TSL-IT.xml",
            options = SourceLoadOptions(acceptancePolicy = SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE)
        )

        println("=== Italian TSL Load Result ===")
        println("Success: ${result.success}")
        println("Entities: ${result.entitiesLoaded}")
        println("Services: ${result.servicesLoaded}")
        println("Identities: ${result.identitiesLoaded}")
        result.error?.let { println("Error: $it") }

        assertTrue(result.success, "Should successfully load Italian TSL: ${result.error}")
        assertTrue(result.entitiesLoaded > 10, "Italy should have many TSPs")
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_NETWORK_TESTS", matches = "true")
    fun `load EU LoTL from URL - expect 0 entities (pointers only)`() = runBlocking {
        val store = InMemoryTrustStore()
        val service = DefaultTrustRegistryService(store)

        val result = service.loadSourceFromUrl(
            sourceId = "eu-lotl",
            url = "https://ec.europa.eu/tools/lotl/eu-lotl.xml",
            options = SourceLoadOptions(acceptancePolicy = SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE)
        )

        println("=== EU LoTL Load Result ===")
        println("Success: ${result.success}")
        println("Entities: ${result.entitiesLoaded}")
        println("Note: EU LoTL contains pointers to member state TSLs, not actual TSPs")

        assertTrue(result.success, "Should successfully load EU LoTL")
        assertEquals(0, result.entitiesLoaded, "LoTL should have 0 direct entities (it has pointers)")

        // Check signature is validated
        val sources = service.listSources().toList()
        val euSource = sources.find { it.sourceId == "eu-lotl" }
        assertNotNull(euSource)
        assertEquals(AuthenticityState.INTEGRITY_VERIFIED, euSource.assurance.authenticityState)
    }

    @Test
    fun `a source URL on uploaded content is stored without registering a refresh`() = runBlocking {
        val json = LoteFixtures.normativeJson()
        withTrustListServer(json, "application/json") { url ->
            val service = DefaultTrustRegistryService(InMemoryTrustStore())
            val result = service.loadSourceFromContent(
                sourceId = "upload",
                content = json,
                sourceUrl = url,
                options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED)
            )
            assertTrue(result.success, result.error)
            assertEquals(url, service.listSources().first().sourceUrl)
            assertFalse(service.refreshSource("upload").success)
        }
    }

    @Test
    fun `unsigned LoTE JSON without a content type requires explicit admission`() = runBlocking {
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        val json = LoteFixtures.normativeJson().replace("Example wallet provider", "Österreich")
        withTrustListServer("\uFEFF$json") { url ->
            val rejected = service.loadSourceFromUrl("json", url, SourceLoadOptions())
            assertEquals(SourceLoadErrorCode.SOURCE_NOT_ACCEPTED, rejected.errorCode)
            assertTrue(service.listSources().toList().isEmpty())

            val result = service.loadSourceFromUrl("json", url, SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED))
            assertTrue(result.success, result.error)
            assertEquals(TrustListFormat.ETSI_TS_119_602_JSON, service.listSources().first().format)
            assertEquals("Österreich", service.listTrustedEntities().first().legalName)
            assertEquals(AuthenticityState.UNVERIFIED, result.assurance?.authenticityState)
        }
    }

    @Test
    fun `authenticated XML is routed by document root even with misleading headers and names`() = runBlocking {
        val signer = TestCertificates.createChain("XML Source Signer")
        val options = SourceLoadOptions(
            acceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
            trustedSignerCertificates = listOf(TestCertificates.pem(signer.root))
        )
        val documents = mapOf(
            TrustListFormat.ETSI_TS_119_612_TRUST_LIST_XML to TslFixtures.nationalTsl,
            TrustListFormat.ETSI_TS_119_612_LIST_OF_TRUST_LISTS_XML to TslFixtures.lotl,
            TrustListFormat.ETSI_TS_119_602_XML to LoteFixtures.normativeXml()
                .replace("Example operator", "TrustServiceStatusList Publisher")
        )
        for ((format, xml) in documents) {
            val signed = XmlDsigTestSigner.signEnveloped(
                xml, signer.root, signer.rootKeyPair.private, XmlDsigTestSigner.ECDSA_SHA256
            )
            withTrustListServer("\uFEFF$signed", "application/json") { url ->
                val service = DefaultTrustRegistryService(InMemoryTrustStore())
                val result = service.loadSourceFromUrl("xml", url, options)
                assertTrue(result.success, "$format: ${result.error}")
                assertEquals(format, service.listSources().first().format)
                assertEquals(AuthenticityState.AUTHENTICATED, result.assurance?.authenticityState)
                val isLotl = format == TrustListFormat.ETSI_TS_119_612_LIST_OF_TRUST_LISTS_XML
                assertEquals(if (isLotl) 2 else 0, result.pointersLoaded)
                assertEquals(if (isLotl) 0 else 1, result.entitiesLoaded)
            }
        }
    }

    @Test
    fun `unsigned XML lists require explicit admission even when served as plain text`() = runBlocking {
        for (xml in listOf(TslFixtures.nationalTsl, LoteFixtures.normativeXml())) {
            withTrustListServer(xml, "text/plain") { url ->
                val service = DefaultTrustRegistryService(InMemoryTrustStore())
                val rejected = service.loadSourceFromUrl("xml", url, SourceLoadOptions())
                assertEquals(SourceLoadErrorCode.SIGNATURE_VALIDATION_FAILED, rejected.errorCode)
                val accepted = service.loadSourceFromUrl("xml", url, SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED))
                assertTrue(accepted.success, accepted.error)
                assertEquals(AuthenticityState.UNVERIFIED, accepted.assurance?.authenticityState)
                assertEquals(1, accepted.entitiesLoaded)
            }
        }
    }

    @Test
    fun `unsupported responses cannot create a source even with verification disabled`() = runBlocking {
        val service = DefaultTrustRegistryService(InMemoryTrustStore())
        val options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNVERIFIED)
        val unknown = listOf(
            "", "-----BEGIN CERTIFICATE-----", "PK\u0003\u0004", "<html>TrustServiceStatusList</html>",
            "e30..AA", "e30.e30.AA.AA.AA"
        )
        val malformed = listOf(
            "<TrustServiceStatusList xmlns=\"urn:unrelated\"/>", "<ListOfTrustedEntities>",
            """<TrustServiceStatusList xmlns="http://uri.etsi.org/02231/v2#"/>""",
            TslFixtures.nationalTsl.replace("<TSLVersionIdentifier>6</TSLVersionIdentifier>", ""),
            "[]", """{"error":"unauthorized"}""", """{"jwt":"e30.e30.AA"}""",
            """{"payload":"e30","signatures":[]}""", """{"protected":"e30","payload":"e30","signature":"AA"}"""
        )
        suspend fun checkResponses(bodies: List<String>, expected: SourceLoadErrorCode) {
            for (body in bodies) {
                withTrustListServer(body, "application/octet-stream") { url ->
                    val result = service.loadSourceFromUrl("invalid", url, options)
                    assertEquals(expected, result.errorCode, body)
                }
            }
        }
        checkResponses(unknown, SourceLoadErrorCode.UNKNOWN_FORMAT)
        checkResponses(malformed, SourceLoadErrorCode.PARSE_FAILED)
        assertTrue(service.listSources().toList().isEmpty())
    }

    @Test
    fun `HTTP error with a valid trust list body is a fetch failure`() = runBlocking {
        withTrustListServer(LoteFixtures.normativeJson(), "application/json", status = 403) { url ->
            val service = DefaultTrustRegistryService(InMemoryTrustStore())
            val result = service.loadSourceFromUrl("error", url, SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED))
            assertEquals(SourceLoadErrorCode.FETCH_FAILED, result.errorCode)
            assertTrue(service.listSources().toList().isEmpty())
        }
    }
}
