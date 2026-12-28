package id.walt.trust

import id.walt.trust.model.SourceAcceptancePolicy
import id.walt.trust.model.SourceLoadErrorCode
import id.walt.trust.model.SourceLoadOptions
import id.walt.trust.model.TrustDecision
import id.walt.trust.model.TrustDecisionCode
import id.walt.trust.model.TrustEvidence
import id.walt.trust.model.TrustedEntityType
import id.walt.trust.service.DefaultTrustRegistryService
import id.walt.trust.store.InMemoryTrustStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/** ETSI TS 119 602 V1.1.1 Annex E: wallet providers with separate issuance and revocation services. */
class WalletProviderListTest {
    private val issuanceA = TestCertificates.createChain("A issuance")
    private val revocationA = TestCertificates.createChain("A revocation")
    private val issuanceB = TestCertificates.createChain("B issuance")
    private val revocationB = TestCertificates.createChain("B revocation")
    private val providerA = Provider("Provider A", "VATAT-U11111111", issuanceA.root, revocationA.root)
    private val providerB = Provider("Provider B", "VATAT-U22222222", issuanceB.root, revocationB.root)

    @Test
    fun `providers of one country keep their own identity in both services`() = runTest {
        for ((a, b) in listOf(providerA to providerB, providerA.copy(registration = null) to providerB.copy(registration = null))) {
            val registry = registry(a, b)
            val decisions = listOf(issuanceA to ISSUANCE, revocationA to REVOCATION, issuanceB to ISSUANCE, revocationB to REVOCATION)
                .map { (chain, service) -> registry.resolve(chain.leaf, service) }
            assertTrue(decisions.all { it.decision == TrustDecisionCode.TRUSTED && it.walletEntry() != null })
            assertEquals(listOf("Provider A", "Provider A", "Provider B", "Provider B"), decisions.map { it.matchedEntity?.legalName })
            val (aIssuance, aRevocation, bIssuance, bRevocation) = decisions
            assertEquals(aIssuance.matchedEntity?.entityId, aRevocation.matchedEntity?.entityId)
            assertEquals(bIssuance.matchedEntity?.entityId, bRevocation.matchedEntity?.entityId)
            assertNotEquals(aIssuance.matchedEntity?.entityId, bIssuance.matchedEntity?.entityId)
        }
    }

    @Test
    fun `a certificate is trusted only for its listed service`() = runTest {
        val registry = registry(providerA, providerB)
        assertEquals(TrustDecisionCode.NOT_TRUSTED, registry.resolve(issuanceA.leaf, REVOCATION).decision)
        assertEquals(TrustDecisionCode.NOT_TRUSTED, registry.resolve(revocationA.leaf, ISSUANCE).decision)
        assertEquals(TrustDecisionCode.NOT_TRUSTED, registry.resolve(TestCertificates.createChain("Unlisted").leaf, REVOCATION).decision)
    }

    @Test
    fun `a directly listed signing certificate also identifies its provider`() = runTest {
        val registry = registry(providerA.copy(revocation = revocationA.leaf), providerB)
        val decision = registry.resolve(revocationA.leaf, REVOCATION)
        assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
        assertNotNull(decision.walletEntry())
        assertEquals(registry.resolve(issuanceA.leaf, ISSUANCE).matchedEntity?.entityId, decision.matchedEntity?.entityId)
    }

    @Test
    fun `a registered provider keeps its ID when its certificates change`() = runTest {
        val registry = registry(providerA, providerB)
        val original = registry.resolve(issuanceA.leaf, ISSUANCE)
        val before = original.matchedEntity?.entityId
        registry.load(list(providerB, providerA))
        assertEquals(original.walletEntry(), registry.resolve(revocationA.leaf, REVOCATION).walletEntry())
        val rotated = TestCertificates.createChain("A rotated revocation")
        registry.load(list(providerB, providerA.copy(revocation = rotated.root)))
        val replacement = registry.resolve(rotated.leaf, REVOCATION)
        assertEquals(before, replacement.matchedEntity?.entityId)
        assertTrue(original.walletEntry() != replacement.walletEntry())
        assertEquals(TrustDecisionCode.NOT_TRUSTED, registry.resolve(revocationA.leaf, REVOCATION).decision)
    }

    @Test
    fun `two entries with one registration identifier are refused`() = runTest {
        val registry = DefaultTrustRegistryService(InMemoryTrustStore())
        val result = registry.loadSourceFromContent(
            "wallets", list(providerA, providerB.copy(registration = providerA.registration)), options = OPTIONS,
        )
        assertEquals(SourceLoadErrorCode.PARSE_FAILED, result.errorCode)
    }

    @Test
    fun `a list that does not follow Annex E gets neither approval by listing nor provider evidence`() = runTest {
        val other = "https://example.org/status"
        val unapproved = DefaultTrustRegistryService(InMemoryTrustStore()).apply { load(list(providerA, approach = other)) }
        assertEquals(TrustDecisionCode.NOT_TRUSTED, unapproved.resolve(issuanceA.leaf, ISSUANCE).decision)

        val granted = DefaultTrustRegistryService(InMemoryTrustStore()).apply { load(list(providerA, approach = other, status = GRANTED)) }
        val decision = granted.resolve(issuanceA.leaf, ISSUANCE)
        assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
        assertEquals(COUNTRY_URI, decision.matchedEntity?.entityId)
        assertEquals(null, decision.walletEntry())
    }

    @Test
    fun `the same CA may serve both roles for one wallet solution`() = runTest {
        val registry = registry(providerA.copy(revocation = issuanceA.root))
        for (role in listOf(null, ISSUANCE, REVOCATION)) {
            val decision = registry.resolve(issuanceA.leaf, role)
            assertEquals(TrustDecisionCode.TRUSTED, decision.decision)
            assertEquals(role ?: ISSUANCE, decision.matchedService?.serviceType)
            assertNotNull(decision.evidence.single { it.type == TrustEvidence.WALLET_PROVIDER_ENTRY }
                .metadata[TrustEvidence.WALLET_SOLUTION])
        }
    }

    @Test
    fun `a shared revocation CA across solutions is ambiguous`() = runTest {
        val registry = registry(providerA.copy(additionalSolution = true))
        assertEquals(TrustDecisionCode.MULTIPLE_MATCHES, registry.resolve(revocationA.leaf, REVOCATION).decision)
        assertEquals(TrustDecisionCode.TRUSTED, registry.resolve(issuanceA.leaf, ISSUANCE).decision)
    }

    @Test
    fun `listing an unrelated service does not imply approval`() = runTest {
        val registry = registry(providerA.copy(issuanceType = "https://example.org/other"))
        assertEquals(TrustDecisionCode.NOT_TRUSTED, registry.resolve(issuanceA.leaf, null).decision)
    }

    private data class Provider(
        val name: String,
        val registration: String?,
        val issuance: X509Certificate,
        val revocation: X509Certificate,
        val additionalSolution: Boolean = false,
        val issuanceType: String = ISSUANCE,
    )

    private fun TrustDecision.walletEntry() = evidence.singleOrNull { it.type == TrustEvidence.WALLET_PROVIDER_ENTRY }?.value

    private suspend fun registry(vararg providers: Provider) =
        DefaultTrustRegistryService(InMemoryTrustStore()).apply { load(list(*providers)) }

    private suspend fun DefaultTrustRegistryService.load(content: String) {
        val result = loadSourceFromContent("wallets", content, options = OPTIONS)
        assertTrue(result.success, result.error)
    }

    private suspend fun DefaultTrustRegistryService.resolve(leaf: X509Certificate, service: String?) = resolveCertificateChain(
        listOf(TestCertificates.derBase64(leaf)), Clock.System.now(), TrustedEntityType.WALLET_PROVIDER, service,
    )

    private fun JsonObjectBuilder.text(name: String, value: String) =
        putJsonArray(name) { addJsonObject { put("lang", "en"); put("value", value) } }

    private fun JsonObjectBuilder.uri(name: String, value: String) =
        putJsonArray(name) { addJsonObject { put("lang", "en"); put("uriValue", value) } }

    private fun list(vararg providers: Provider, approach: String = ANNEX_E_APPROACH, status: String? = null) = buildJsonObject {
        putJsonObject("LoTE") {
            putJsonObject("ListAndSchemeInformation") {
                put("LoTEVersionIdentifier", 1); put("LoTESequenceNumber", 1)
                put("LoTEType", "http://uri.etsi.org/19602/LoTEType/EUWalletProvidersList")
                put("StatusDeterminationApproach", approach)
                text("SchemeOperatorName", "Example operator"); put("SchemeTerritory", "EU")
                put("ListIssueDateTime", "2026-01-01T00:00:00Z"); put("NextUpdate", "2099-01-01T00:00:00Z")
            }
            putJsonArray("TrustedEntitiesList") {
                providers.forEach { provider ->
                    addJsonObject {
                        putJsonObject("TrustedEntityInformation") {
                            text("TEName", provider.name)
                            provider.registration?.let { text("TETradeName", it) }
                            putJsonObject("TEAddress") {
                                putJsonArray("TEPostalAddress") {
                                    addJsonObject {
                                        put("lang", "en"); put("StreetAddress", "Example street 1")
                                        put("Locality", "Vienna"); put("Country", "AT")
                                    }
                                }
                                uri("TEElectronicAddress", "https://example.org")
                            }
                            uri("TEInformationURI", COUNTRY_URI)
                        }
                        putJsonArray("TrustedEntityServices") {
                            val roles = mutableListOf(
                                Triple(provider.issuanceType, provider.issuance, "Example wallet"),
                                Triple(REVOCATION, provider.revocation, "Example wallet"),
                            )
                            if (provider.additionalSolution) roles += Triple(REVOCATION, provider.revocation, "Other wallet")
                            for ((type, certificate, solution) in roles) {
                                addJsonObject {
                                    putJsonObject("ServiceInformation") {
                                        text("ServiceName", solution)
                                        putJsonObject("ServiceDigitalIdentity") {
                                            putJsonArray("X509Certificates") {
                                                addJsonObject { put("val", TestCertificates.derBase64(certificate)) }
                                            }
                                        }
                                        put("ServiceTypeIdentifier", type)
                                        status?.let { put("ServiceStatus", it) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }.toString()

    private companion object {
        const val ISSUANCE = "http://uri.etsi.org/19602/SvcType/WalletSolution/Issuance"
        const val REVOCATION = "http://uri.etsi.org/19602/SvcType/WalletSolution/Revocation"
        const val ANNEX_E_APPROACH = "http://uri.etsi.org/19602/WalletProvidersList/StatusDetn/EU"
        const val COUNTRY_URI = "http://uri.etsi.org/19602/ListOfTrustedEntities/WalletProvider/AT"
        const val GRANTED = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted"
        val OPTIONS = SourceLoadOptions(SourceAcceptancePolicy.ALLOW_UNSIGNED)
    }
}
