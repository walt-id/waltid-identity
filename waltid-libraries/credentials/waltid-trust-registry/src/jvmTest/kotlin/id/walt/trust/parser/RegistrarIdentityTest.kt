package id.walt.trust.parser

import id.walt.trust.TestCertificates
import id.walt.trust.model.SourceAcceptancePolicy
import id.walt.trust.model.SourceLoadOptions
import id.walt.trust.model.TrustDecisionCode
import id.walt.trust.model.TrustedEntityType
import id.walt.trust.service.DefaultTrustRegistryService
import id.walt.trust.store.InMemoryTrustStore
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

class RegistrarIdentityTest {
    @Test
    fun `same-country registrars retain distinct identities through JSON and XML reloads`() = runTest {
        val chains = listOf(TestCertificates.createChain("First registrar"), TestCertificates.createChain("Second registrar"))
        val roots = chains.map { TestCertificates.derBase64(it.root) }
        val now = Clock.System.now()
        val json = LoteFixtures.normativeJson().replace("EUWalletProvidersList", "EUWRPRCProvidersList")
            .replace("WalletProvider/AT", "WRPRCProvider/AT").replace("WalletSolution/Issuance", "WRPRC/Issuance")
            .replace("\"X509SubjectNames\": [\"CN=Wallet Provider,O=Example,C=AT\"]", "\"X509Certificates\": [{\"val\":\"${roots[0]}\"}]")
            .replace("2026-07-21T00:00:00Z", (now - 1.days).toString()).replace("2026-08-21T00:00:00Z", (now + 30.days).toString())
        val lote = Json.parseToJsonElement(json).jsonObject.getValue("LoTE").jsonObject
        val firstJson = lote.getValue("TrustedEntitiesList").jsonArray.single()
        val secondJson = Json.parseToJsonElement(firstJson.toString().replace(roots[0], roots[1]))
        val xml = LoteFixtures.normativeXml().replace("EUWalletProvidersList", "EUWRPRCProvidersList")
            .replace("WalletProvider/AT", "WRPRCProvider/AT").replace("WalletSolution/Issuance", "WRPRC/Issuance")
            .replace("<X509SubjectName>CN=Wallet Provider,O=Example,C=AT</X509SubjectName>", "<X509Certificate>${roots[0]}</X509Certificate>")
            .replace("2026-07-21T00:00:00Z", (now - 1.days).toString()).replace("2026-08-21T00:00:00Z", (now + 30.days).toString())
        val firstXml = xml.substringAfter("<TrustedEntitiesList>").substringBefore("</TrustedEntitiesList>")
        val secondXml = firstXml.replace(roots[0], roots[1])
        for (format in listOf("json", "xml")) {
            val registry = DefaultTrustRegistryService(InMemoryTrustStore())
            var savedIds: Set<String>? = null
            for (reversed in listOf(false, true)) {
                val content = if (format == "json") {
                    JsonObject(mapOf("LoTE" to JsonObject(lote + ("TrustedEntitiesList" to
                        JsonArray(if (reversed) listOf(secondJson, firstJson) else listOf(firstJson, secondJson)))))).toString()
                } else xml.replace(firstXml, if (reversed) secondXml + firstXml else firstXml + secondXml)
                val loaded = registry.loadSourceFromContent("registrars-$format", content,
                    options = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED))
                assertTrue(loaded.success, loaded.error)
                val ids = registry.listTrustedEntities().toList().map { it.entityId }.toSet()
                assertEquals(2, ids.size)
                assertTrue(ids.all { it.startsWith("registrars-$format::") })
                savedIds?.let { assertEquals(it, ids) }
                savedIds = ids
                for (chain in chains) {
                    val decision = registry.resolveCertificateChain(listOf(TestCertificates.derBase64(chain.leaf)), now,
                        TrustedEntityType.REGISTRATION_CERTIFICATE_PROVIDER, "http://uri.etsi.org/19602/SvcType/WRPRC/Issuance")
                    assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
                }
            }
        }
    }
}
