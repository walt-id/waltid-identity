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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class HaipIssuerMatrixTest {
    private fun fixture(name: String) = ConfigFactory.parseString(
        requireNotNull(javaClass.getResource("/issuer2/$name.conf")).readText()).resolve()

    @Test
    fun eachPlanRegistersBothWalletClientsAtItsOwnSuiteCallback() {
        val base = Json.parseToJsonElement("""{"client":{"jwks":"first"},"client2":{"jwks":"second"}}""").jsonObject
        val callbacks = HaipIssuerMatrix.registeredCallbacks
        assertEquals(16, callbacks.size)
        assertEquals(8, callbacks.values.distinct().size)
        for (registration in HaipIssuerMatrix.registrations) {
            val plan = registration.configure(base)
            val alias = plan.getValue("alias").jsonPrimitive.content
            for (key in listOf("client", "client2")) {
                val client = plan.getValue(key).jsonObject
                assertEquals(base.getValue(key).jsonObject["jwks"], client["jwks"])
                val id = client.getValue("client_id").jsonPrimitive.content
                assertEquals("https://localhost:8443/test/a/$alias/callback", callbacks.getValue(id).jsonPrimitive.content)
            }
        }
    }

    @Test
    fun unreadableLogsPreserveAdverseVerdictsAndBlockPassesAndSkips() = runBlocking {
        val report = reportWithSkip()
        for (outcome in listOf("failed", "warning", "review", "passed", "skipped", "blocked")) {
            val original = report.cases.last().copy(outcome = outcome, result = outcome.uppercase(), detail = "Original")
            val observed = HaipIssuerMatrix.collectEvidence(original) { throw java.io.IOException("private") }
            val expected = if (outcome in listOf("passed", "skipped")) "blocked" else outcome
            assertEquals(original.copy(outcome = expected, evidenceError = "Could not read suite log: IOException"), observed)
            val updated = report.copy(cases = listOf(report.cases.first(), observed))
            assertTrue(HaipIssuerMatrix.acceptanceProblems(updated, false).isNotEmpty())
        }
        for (id in listOf(null, " ")) {
            val missingId = report.cases.first().copy(testId = id)
            val observed = HaipIssuerMatrix.collectEvidence(missingId) { error("Unexpected read") }
            assertEquals(missingId.copy(outcome = "blocked", evidenceError = "Missing suite test ID"), observed)
        }
    }

    @Test
    fun emptyLogsCannotQualifyPassesOrAllowedSkipsAndPreserveAdverseVerdicts() = runBlocking {
        val report = reportWithSkip()
        val passed = report.cases.first()
        for (original in report.cases) {
            val observed = HaipIssuerMatrix.collectEvidence(original) { emptyList() }
            assertEquals(original.copy(outcome = "blocked", evidenceError = "Suite returned an empty test log"), observed)
            val updated = report.copy(cases = listOf(passed, observed))
            assertTrue(HaipIssuerMatrix.acceptanceProblems(updated, false).isNotEmpty())
        }
        for (verdict in listOf("FAILED", "WARNING", "REVIEW")) {
            val original = passed.copy(outcome = verdict.lowercase(), result = verdict, detail = "Original")
            val observed = HaipIssuerMatrix.collectEvidence(original) { emptyList() }
            assertEquals(original.copy(evidenceError = "Suite returned an empty test log"), observed)
        }
    }

    @Test
    fun incompleteOrMismatchedLogsBlockPassesAndAllowedSkips() = runBlocking {
        val report = reportWithSkip()
        for (case in report.cases) {
            val check = TestLogEntry(testId = case.testId, result = "SUCCESS", src = "Check")
            val finish = TestLogEntry(testId = case.testId, result = "FINISHED", src = case.module, testModuleResult = case.result)
            for (log in listOf(
                listOf(check.copy(testId = null), finish),
                listOf(check.copy(testId = "other"), finish),
                listOf(check),
                listOf(finish.copy(src = "other-module")),
                listOf(finish.copy(testModuleResult = "FAILED")),
                listOf(finish, finish.copy(testModuleResult = "FAILED")),
                listOf(finish, check.copy(result = "INTERRUPTED")),
            )) {
                val observed = HaipIssuerMatrix.collectEvidence(case) { log }
                assertNotNull(observed.evidenceError)
                assertEquals(case.copy(outcome = "blocked", evidenceError = observed.evidenceError), observed)
            }
        }
    }

    @Test
    fun aConflictingCompletionKeepsTheOriginalAdverseVerdict() = runBlocking {
        val passed = reportWithSkip().cases.first()
        val finish = TestLogEntry(testId = passed.testId, result = "FINISHED", src = passed.module, testModuleResult = "PASSED")
        for (original in listOf(
            passed.copy(outcome = "failed", result = "FAILED", detail = "Original"),
            passed.copy(outcome = "warning", result = "WARNING"),
            passed.copy(outcome = "review", result = "REVIEW"),
            passed.copy(outcome = "failed", result = "FAILED", status = "INTERRUPTED"),
        )) {
            val observed = HaipIssuerMatrix.collectEvidence(original) { listOf(finish) }
            assertNotNull(observed.evidenceError)
            assertEquals(original.copy(evidenceError = observed.evidenceError), observed)
        }
    }

    @Test
    fun matchingCompletionKeepsIntermediateReviewAndAllowsCleanupAfterTheMarker() = runBlocking {
        val report = reportWithSkip()
        val recorded = report.cases.map { case ->
            HaipIssuerMatrix.collectEvidence(case) { id ->
                listOf(
                    TestLogEntry(testId = id, result = "SUCCESS", src = "Check"),
                    TestLogEntry(testId = id, result = "REVIEW", src = "ErrorPage"),
                    TestLogEntry(testId = id, result = "FINISHED", src = case.module, testModuleResult = case.result),
                    TestLogEntry(testId = id, result = "INFO", src = "Cleanup"),
                )
            }
        }
        val prompt = HaipIssuerMatrix.Finding("REVIEW", "ErrorPage", null, null)
        assertEquals(report.cases.map { it.copy(successfulChecks = listOf("Check"), findings = listOf(prompt)) }, recorded)
        assertTrue(HaipIssuerMatrix.acceptanceProblems(report.copy(cases = recorded), batchRequired = false).isEmpty())
    }

    @Test
    fun certificationCoverageRequiresEachModuleWithItsSuiteVariant() {
        val cases = HaipIssuerMatrix.requiredCases
        assertEquals(63, cases.distinctBy { it.module to it.variant }.size)
        assertTrue(HaipIssuerMatrix.coverageProblems(cases.reversed(), true).isEmpty())
        val happy = cases.filter { it.module == "oid4vci-1_0-issuer-happy-flow" }
        val plain = happy.single { it.variant["vci_credential_encryption"] == JsonPrimitive("plain") }
        val encrypted = happy.single { it.variant["vci_credential_encryption"] == JsonPrimitive("encrypted") }
        val offered = (cases - encrypted + plain).map {
            it.copy(outcome = "passed", result = "PASSED", status = "FINISHED", detail = null)
        }
        val report = HaipIssuerMatrix.Report("mdoc", "wallet_initiated", "jwt")
            .withInventory("plan", offered, batchRequired = true)
        val missing = report.coverageProblems.single()
        assertContains(missing, "encrypted")
        assertEquals(listOf(missing), HaipIssuerMatrix.acceptanceProblems(report, true))

        val directory = kotlin.io.path.createTempDirectory("haip-report").toFile()
        try {
            val json = Json { encodeDefaults = true }
            directory.resolve("mdoc-wallet_initiated-jwt.json").writeText(json.encodeToString(report))
            val failure = plain.copy(outcome = "failed", result = "FAILED", detail = "Original failure",
                evidenceError = "Unreadable log")
            val other = report.copy(proof = "attestation", cases = listOf(failure), coverageProblems = emptyList())
            directory.resolve("mdoc-wallet_initiated-attestation.json").writeText(json.encodeToString(other))
            val process = ProcessBuilder("python3", "haip-issuer-summary.py", directory.absolutePath)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), output)
            val summary = directory.resolve("summary.md").readText()
            assertContains(summary, "| mdoc | wallet_initiated | 64 | 63 | 1 |")
            assertContains(summary, "mdoc / wallet_initiated / [jwt](mdoc-wallet_initiated-jwt.json) — $missing")
            assertContains(summary, "Original failure")
            assertContains(summary, "Unreadable log")
        } finally {
            directory.deleteRecursively()
        }
        val withoutFapi = cases.filterNot { it.module.startsWith("fapi2-") }
        assertEquals(40, HaipIssuerMatrix.coverageProblems(withoutFapi, true).size)
        val withoutBatch = cases.filterNot { it.module.endsWith("-batch-issuance") }
        assertContains(HaipIssuerMatrix.coverageProblems(withoutBatch, true).single(), "batch-issuance")
        assertTrue(HaipIssuerMatrix.coverageProblems(withoutBatch, false).isEmpty())
    }

    @Test
    fun fullPlansCoverBothProofsAndSelectTheAdvertisedDataset() {
        val metadata = fixture("credential-issuer-metadata-key-attestation").getConfig("credentialConfigurations")
        val profiles = fixture("issuer2-profiles-ci").getConfig("profiles")
        val variants = HaipIssuerMatrix.variants
        val expected = listOf("sd_jwt_vc", "mdoc").flatMap { format ->
            listOf("wallet_initiated", "issuer_initiated").flatMap { flow ->
                listOf("jwt", "attestation").map { proof -> Triple(format, flow, proof) }
            }
        }
        assertEquals(expected.size, variants.size)
        assertEquals(expected.toSet(), variants.map {
            Triple(it.credentialFormat, it.authorizationCodeFlowVariant, requireNotNull(it.credentialProofType))
        }.toSet())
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
    fun onlyAttestationPlansCanSkipTheInvalidJwtSignatureCase() {
        val signature = "oid4vci-1_0-issuer-fail-invalid-jwt-proof-signature"
        val report = reportWithSkip(signature)
        assertTrue(HaipIssuerMatrix.acceptanceProblems(report, batchRequired = false).isEmpty())
        assertTrue(HaipIssuerMatrix.acceptanceProblems(report.copy(proof = "jwt"), batchRequired = false).isNotEmpty())
        val unexpected = reportWithSkip("oid4vci-1_0-issuer-happy-flow")
        assertTrue(HaipIssuerMatrix.acceptanceProblems(unexpected, batchRequired = false).isNotEmpty())
    }

    @Test
    fun batchCoverageIsRequiredForBothProofsWhenSupported() {
        val batch = "oid4vci-1_0-issuer-batch-issuance"
        for (proof in listOf("attestation", "jwt")) {
            val report = reportWithSkip(batch).copy(proof = proof)
            assertTrue(HaipIssuerMatrix.acceptanceProblems(report, batchRequired = false).isEmpty())
            assertTrue(HaipIssuerMatrix.acceptanceProblems(report, batchRequired = true).isNotEmpty())
            val missing = report.copy(cases = report.cases.take(1))
            assertTrue(HaipIssuerMatrix.acceptanceProblems(missing, batchRequired = true).isNotEmpty())
            val covered = report.copy(cases = listOf(report.cases.first().copy(module = batch)))
            assertTrue(HaipIssuerMatrix.acceptanceProblems(covered, batchRequired = true).isEmpty())
        }
    }

    @Test
    fun terminalVerdictControlsAcceptanceAndAllSkippedPlansFail() {
        val report = reportWithSkip("oid4vci-1_0-issuer-batch-issuance")
        val prompt = HaipIssuerMatrix.Finding("REVIEW", "ErrorPage", "Provide a screenshot", null)
        val passed = report.cases.first().copy(findings = listOf(prompt))
        assertTrue(HaipIssuerMatrix.acceptanceProblems(report.copy(cases = listOf(passed)), false).isEmpty())
        assertTrue(HaipIssuerMatrix.acceptanceProblems(report.copy(cases = report.cases.drop(1)), false).isNotEmpty())
        for (verdict in listOf("WARNING", "REVIEW", "FAILED")) {
            val other = passed.copy(result = verdict, outcome = verdict.lowercase())
            assertTrue(HaipIssuerMatrix.acceptanceProblems(report.copy(cases = listOf(passed, other)), false).isNotEmpty())
        }
    }

    private fun reportWithSkip(module: String = "oid4vci-1_0-issuer-fail-invalid-jwt-proof-signature"): HaipIssuerMatrix.Report {
        val passed = HaipIssuerMatrix.Case("oid4vci-1_0-issuer-metadata-test", JsonObject(emptyMap()),
            outcome = "passed", testId = "metadata", status = "FINISHED", result = "PASSED", detail = null)
        val skipped = passed.copy(module = module, testId = "skipped", outcome = "skipped", result = "SKIPPED")
        return HaipIssuerMatrix.Report("mdoc", "wallet_initiated", "attestation", planId = "plan",
            error = null, cases = listOf(passed, skipped))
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
