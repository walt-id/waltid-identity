package id.walt.openid4vp.conformance

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigUtil
import id.walt.openid4vp.conformance.testplans.HaipIssuerMatrix
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module
import id.walt.openid4vp.conformance.testplans.plans.vci.issuer.IssuerVariantModuleRunResult
import id.walt.openid4vp.conformance.testplans.plans.vci.issuer.deriveIssuerCredentialProfileId
import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunResult
import id.walt.openid4vp.conformance.testplans.runner.pendingBrowserInteractions
import id.walt.openid4vp.conformance.testplans.runner.activeIssuerExpirySeconds
import id.walt.openid4vp.conformance.testplans.runner.req.CredentialOfferAuthMethod
import kotlinx.serialization.json.*
import kotlin.test.*

class HaipIssuerMatrixTest {
    private fun fixture(name: String) = ConfigFactory.parseString(
        requireNotNull(javaClass.getResource("/issuer2/$name.conf")).readText()).resolve()

    @Test
    fun fullPlansCoverBothProofsAndSelectTheAdvertisedDataset() {
        val metadata = fixture("credential-issuer-metadata-key-attestation").getConfig("credentialConfigurations")
        val profiles = fixture("issuer2-profiles-ci").getConfig("profiles")
        val variants = HaipIssuerMatrix.variants
        assertEquals(8, variants.size)
        assertEquals(4, variants.distinctBy { it.testPlanCreationVariant() }.size)
        for (v in variants) {
            assertEquals("oid4vci-1_0-issuer-haip-test-plan", v.conformanceTestPlanName)
            val id = HaipIssuerMatrix.configurationId(v)
            val profile = profiles.getConfig(deriveIssuerCredentialProfileId(id))
            val catalog = metadata.getConfig(ConfigUtil.quoteString(id))
            assertEquals(id, catalog.getString("scope"))
            assertEquals(id, profile.getString("credentialConfigurationId"))
            assertEquals(setOf(v.credentialProofType), catalog.getConfig("proof_types_supported").root().keys)
            assertEquals(if (v.authorizationCodeFlowVariant == "issuer_initiated") CredentialOfferAuthMethod.AUTHORIZED else null,
                v.credentialOfferAuthMethod)
            for (claim in catalog.getConfigList("credential_metadata.claims")) {
                val path = claim.getStringList("path")
                assertTrue(profile.getConfig("credentialData").hasPath(ConfigUtil.joinPath(path)), path.toString())
                if (v.credentialFormat == "sd_jwt_vc") assertTrue(profile.getBoolean("selectiveDisclosure.fields.${path.first()}.sd"))
            }
        }
    }

    @Test
    fun inventoryKeepsRepeatedNamesAndPendingFapiCases() {
        fun module(encryption: String) = Module("happy-flow", variant = buildJsonObject { put("vci_credential_encryption", encryption) })
        val modules = listOf(module("plain"), module("encrypted"), Module("fapi2-discovery"))
        val cases = HaipIssuerMatrix.inventory(modules)
        assertEquals(modules.map { it.testModule to it.variant }, cases.map { it.module to it.variant })
        assertTrue(cases.all { it.outcome == "blocked" && it.testId == null })
        listOf("FILTER_FORMATS", "MODULE_GROUPS", "MODULES", "EXCLUDED_MODULES", "VARIANT_ID", "PROOF_MODES").forEach {
            assertFailsWith<IllegalArgumentException> { HaipIssuerMatrix.requireCompleteSelection(mapOf("OPENID4VCI_CONFORMANCE_$it" to "partial")) }
        }
    }

    @Test
    fun onlyCaptureAnErrorDocumentRenderedAtTheIssuerAuthorizationEndpoint() {
        val issuer = java.net.URI.create("https://localhost:9443/openid4vci")
        val url = "$issuer/authorize?request_uri=test"
        assertTrue(id.walt.openid4vp.conformance.testplans.runner.isIssuerErrorResponse(issuer, url, 400))
        for (other in listOf(url.replace("9443", "8443"), url.replace("https:", "http:"), url.replace("authorize", "callback"))) {
            assertFalse(id.walt.openid4vp.conformance.testplans.runner.isIssuerErrorResponse(issuer, other, 400))
        }
        assertFalse(id.walt.openid4vp.conformance.testplans.runner.isIssuerErrorResponse(issuer, url, 200))
    }

    @Test
    fun fullPlanBrowserConsumesOnlyTheOccurrencesStillOnTheSuiteQueue() {
        val url = JsonPrimitive("https://localhost/authorize")
        val visited = TestRunResult.Browser(showQrCode = false, visited = listOf(url))
        val now = kotlin.time.Clock.System.now()
        val state = TestRunResult("id", "module", now, now, TestRunResult.Owner("issuer", "owner"), visited, buildJsonObject {})
        assertTrue(state.pendingBrowserInteractions().isEmpty())
        assertEquals(url.content, state.copy(browser = visited.copy(urls = listOf(url))).pendingBrowserInteractions().single().url)
    }

    @Test
    fun expiryWaitExtendsTheBrowserTimeoutOnlyWhileTheSuiteTimerIsRunning() {
        val pause = TestLogEntry(src = "WaitForExpiry", result = "SUCCESS", msg = "Pausing for 90 seconds")
        val resume = pause.copy(msg = "Woke up after 90 seconds sleep")
        assertEquals(90, activeIssuerExpirySeconds(listOf(pause)))
        assertEquals(0, activeIssuerExpirySeconds(listOf(pause, resume)))
        assertEquals(0, activeIssuerExpirySeconds(listOf(pause.copy(src = "AnotherCondition"))))
    }

    @Test
    fun terminalVerdictsAreCountedIndividually() {
        for (result in listOf("WARNING", "REVIEW", "SKIPPED", "FAILED")) {
            assertEquals(result.lowercase(), HaipIssuerMatrix.outcome(IssuerVariantModuleRunResult("test", status = "FINISHED", result = result)))
        }
        assertEquals("passed", HaipIssuerMatrix.outcome(IssuerVariantModuleRunResult("negative", status = "FINISHED", result = "PASSED", accepted = true)))
        assertEquals("blocked", HaipIssuerMatrix.outcome(IssuerVariantModuleRunResult("pending", status = "WAITING")))
        assertEquals("blocked", HaipIssuerMatrix.outcome(IssuerVariantModuleRunResult("pending", status = "WAITING", result = "WARNING")))
        assertEquals("failed", HaipIssuerMatrix.outcome(IssuerVariantModuleRunResult("fatal", status = "INTERRUPTED", result = "FAILED")))
        for (verdict in listOf("SKIPPED", "WARNING", "REVIEW", "PASSED")) {
            val interrupted = IssuerVariantModuleRunResult("unfinished", status = "INTERRUPTED", result = verdict)
            assertEquals("blocked", HaipIssuerMatrix.outcome(interrupted))
        }
    }
}
