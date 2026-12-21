package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.adapter.INVOCATION_HEADER
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode.CI
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode.FULL_PLAN
import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Entry
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Role.VCI_WALLET
import id.walt.openid4vp.conformance.report.FullPlanAttempts.Attempt
import id.walt.openid4vp.conformance.report.FullPlanEvidence
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.plans.vci.wallet.VciWalletTestPlan
import id.walt.openid4vp.conformance.testplans.runner.VciWalletTestPlanRunner
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class VciWalletOutcomeTest {
    @TempDir lateinit var root: Path

    private val fapi = "fapi2-security-profile-final-client-test-"
    private val invalidIssuer = fapi + "invalid-authorization-response-iss"
    private val issuance = "oid4vci-1_0-wallet-test-credential-issuance"
    private val plan = object : VciWalletTestPlan {
        override val description = "VCI"
        override val configuration = JsonObject(emptyMap())
        override val variant = mapOf("credential_format" to "mdoc",
            "vci_authorization_code_flow_variant" to "wallet_initiated")
    }

    @Test
    fun fiveFapiRejectionsAndSuccessfulStorageKeepTheirActionsOnASuitePass() = runTest {
        val actions = mapOf(
            fapi + "discovery-issuer-mismatch" to "ISSUER_METADATA",
            invalidIssuer to "INVALID_CALLBACK",
            fapi + "remove-authorization-response-iss" to "INVALID_CALLBACK",
            fapi + "ensure-authorization-response-with-invalid-state-fails" to "INVALID_CALLBACK",
            fapi + "ensure-authorization-response-with-invalid-missing-state-fails" to "INVALID_CALLBACK",
            fapi + "token-endpoint-response-without-expires_in" to "STORED",
        )
        for ((module, expected) in actions) {
            val result = exercise(module, expected)
            assertEquals(expected, result.expectedWalletStatus)
            assertTrue(result.passed)
            assertTrue(result.isAccepted(mode = FULL_PLAN))
            val mismatch = exercise(module, if (expected == "STORED") "INVALID_CALLBACK" else "STORED")
            assertEquals(expected, mismatch.expectedWalletStatus)
            assertFalse(mismatch.passed)
            assertFalse(mismatch.isAccepted(mode = FULL_PLAN))
            assertContains(checkNotNull(mismatch.errorMessage), "Expected wallet outcome $expected")
        }
        // A genuine SDK failure other than the intended rejection is still a specific observation.
        assertFalse(exercise(invalidIssuer, "NETWORK").isAccepted(mode = FULL_PLAN))
    }

    @Test
    fun fullPlanBatchRequiresHolderProofEvenWhenTheSuitePasses() = runTest {
        val batch = "oid4vci-1_0-wallet-test-batch-credential-issuance"
        val missing = exercise(batch, "BATCH_BINDING_UNVERIFIED")
        assertFalse(missing.isAccepted(mode = FULL_PLAN))
        assertEquals("PASSED", missing.suiteResult)
        assertTrue(exercise(batch, "STORED").isAccepted(mode = FULL_PLAN))
    }

    @Test
    fun repeatedIssuanceModulesRetainTheirOwnVariantAndTestId() = runTest {
        for ((index, axes) in listOf("immediate" to "plain", "deferred" to "plain", "immediate" to "encrypted").withIndex()) {
            val result = exercise(issuance, "STORED", index = index, issuanceMode = axes.first, encryption = axes.second)
            assertEquals("STORED", result.expectedWalletStatus)
            assertTrue(result.isAccepted(mode = FULL_PLAN))
            assertContains(result.testName, "vci_credential_issuance_mode=${axes.first}")
            assertContains(result.testName, "vci_credential_encryption=${axes.second}")
        }
    }

    @Test
    fun anInterruptionNeverCreditsOrReplacesTheActionOrInventsAVerdict() = runTest {
        for (verdict in listOf(null, "WARNING", "PASSED")) {
            val result = exercise(invalidIssuer, "INVALID_CALLBACK", "INTERRUPTED", verdict)
            assertEquals("INVALID_CALLBACK", result.expectedWalletStatus)
            assertFalse(result.passed)
            assertFalse(result.isAccepted(mode = CI))
            assertFalse(result.isAccepted(mode = FULL_PLAN))
        }
        val early = exercise(invalidIssuer, null, "INTERRUPTED", null)
        assertEquals("INVALID_CALLBACK", early.expectedWalletStatus)
        assertNull(early.walletStatus)
        assertFalse(early.isAccepted(mode = FULL_PLAN))
    }

    @Test
    fun failedPollingAndCancellationRetainTheKnownOutcome() = runTest {
        val failure = exercise(issuance, "STORED", "UNAVAILABLE", null)
        assertFalse(failure.isAccepted(mode = FULL_PLAN))
        assertEquals("ERROR", failure.conformanceResult)
        assertNull(failure.suiteResult)
        val timeout = exercise(issuance, "STORED", "RUNNING", null)
        assertFalse(timeout.isAccepted(mode = FULL_PLAN))
        assertEquals("TIMEOUT", timeout.conformanceResult)
        assertNull(timeout.suiteResult)
        assertFailsWith<CancellationException> { exercise(invalidIssuer, "INVALID_CALLBACK", "CANCEL", null) }
        val cancelled = attempts(root.resolve("cancel")).single()
        assertEquals("CANCELLED", cancelled.outcome)
        assertEquals("INVALID_CALLBACK", cancelled.expectedWalletStatus)
        assertEquals("INVALID_CALLBACK", cancelled.walletStatus)
    }

    @Test
    fun ordinaryCiRetainsItsVerdictAndSkipPolicyWithoutWritingFullPlanEvidence() = runTest {
        for (verdict in listOf("WARNING", "REVIEW", "SKIPPED", "FAILED")) {
            val result = exercise(issuance, "STORED", verdict = verdict, mode = CI)
            assertEquals(verdict != "FAILED", result.isAccepted(mode = CI))
            assertEquals(verdict in setOf("WARNING", "REVIEW"), result.passed)
            assertFalse(result.isAccepted(mode = FULL_PLAN))
        }
        assertFalse(exercise(invalidIssuer, "STORED", mode = CI).isAccepted(mode = CI))
        assertTrue(exercise(invalidIssuer, "INVALID_CALLBACK", mode = CI).isAccepted(mode = CI))
    }

    @Test
    fun scopeOnlyCiRequiresStorageEvenWhenTheSuitePasses() = runTest {
        val module = "oid4vci-1_0-wallet-happy-path-with-scopes-without-authorization-details-in-token-response"
        val stored = exercise(module, "STORED", mode = CI)
        assertEquals("PASSED", stored.suiteResult)
        assertEquals("STORED", stored.walletStatus)
        assertTrue(stored.isAccepted(mode = CI))
        assertTrue(stored.passed)
        assertFalse(exercise(module, "STORED", verdict = "SKIPPED", mode = CI).passed)
        assertFalse(exercise(module, "INVALID_CALLBACK", mode = CI).isAccepted(mode = CI))
    }

    @Test
    fun ordinaryCiSkipsUnselectedFapiWithoutInventingAWalletOrSuiteResponse() = runTest {
        val engine = MockEngine { request ->
            assertEquals("/api/plan", request.url.encodedPath)
            respond("""{"id":"plan","name":"wallet","modules":[{"testModule":"$invalidIssuer"}]}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val result = HttpClient(engine) { install(ContentNegotiation) { json() } }.use { client ->
            VciWalletTestPlanRunner(plan, "suite.example", 443, client,
                conformance = ConformanceInterface("suite.example", 443, client), reportRoot = root.toString(),
            ).test().single()
        }
        assertTrue(result.isAccepted(mode = CI))
        assertFalse(result.isAccepted(mode = FULL_PLAN))
        val row = Json.decodeFromString<List<Entry>>(Files.readString(root.resolve("vci-wallet/results.json"))).single()
        assertEquals("skipped", row.status)
        assertEquals("INVALID_CALLBACK", row.expectedWalletStatus)
        assertNull(row.walletStatus)
        assertNull(row.testId)
        assertNull(row.suiteStatus)
        assertNull(row.suiteResult)
    }

    @Test
    fun vpWalletStillRequiresItsExactObservedActionAndAFinishedTest() {
        val pass = TestPlanResult("presentation", "test", "FINISHED", "PASSED",
            walletStatus = "REJECTED", expectedWalletStatus = "REJECTED")
        assertTrue(pass.passed)
        assertTrue(pass.isAccepted(mode = FULL_PLAN))
        assertTrue(pass.copy(conformanceResult = "REVIEW").isAccepted(mode = CI))
        assertFalse(pass.copy(conformanceResult = "REVIEW").isAccepted(mode = FULL_PLAN))
        for (result in listOf(pass.copy(walletStatus = null), pass.copy(walletStatus = "PRESENTED"),
            pass.copy(conformanceStatus = "INTERRUPTED"), pass.copy(blockerReason = "Missing evidence"))) {
            assertFalse(result.passed)
            assertFalse(result.isAccepted(mode = CI))
            assertFalse(result.isAccepted(mode = FULL_PLAN))
        }
    }

    private fun attempts(dir: Path, index: Int = 0): List<Attempt> =
        Json.decodeFromString(Files.readString(dir.resolve("attempts/plan/$index.json")))

    private suspend fun exercise(
        name: String,
        receipt: String?,
        status: String = "FINISHED",
        verdict: String? = "PASSED",
        mode: ConformanceExecutionMode = FULL_PLAN,
        index: Int = 0,
        issuanceMode: String = "immediate",
        encryption: String = "plain",
    ): TestPlanResult {
        val dir = if (status == "CANCEL") root.resolve("cancel") else Files.createTempDirectory(root, "action-")
        val id = "test-$index"
        val module = Module(name, variant = buildJsonObject {
            put("vci_credential_issuance_mode", issuanceMode)
            put("vci_credential_encryption", encryption)
        })
        val time = "2026-01-01T00:00:00Z"
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        var dispatched = false
        val engine = MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/api/runner" -> """{"id":"$id","name":"$name","url":"https://suite.example/test"}"""
                "/api/runner/$id" -> if (request.method == HttpMethod.Delete) "{}" else
                    """{"id":"$id","name":"$name","created":"$time","updated":"$time",
                        "owner":{"iss":"local","sub":"test"},"browser":{"show_qr_code":false},
                        "exposed":{"credential_issuer":"https://suite.example/issuer"}}"""
                "/api/info/$id" -> {
                    val waiting = receipt != null && !dispatched
                    if (!waiting && status == "CANCEL") throw CancellationException()
                    if (!waiting && status == "UNAVAILABLE") return@MockEngine respond("CANARY", HttpStatusCode.NotFound)
                    """{"_id":"$id","testId":"$id","testName":"$name","variant":${module.variant},"started":"$time",
                        "config":{"private":"CANARY"},"owner":{"iss":"local","sub":"test"},"planId":"plan",
                        "status":"${if (waiting) "WAITING" else status}","result":${JsonPrimitive(verdict)},"version":"test"}"""
                }
                "/api/log/$id" -> "[]"
                "/issuance-session" -> {
                    assertFalse(dispatched)
                    dispatched = true
                    if (name.endsWith("-batch-credential-issuance")) {
                        val verified = receipt == "STORED"
                        """{"type":"stored","invocationId":"${request.headers[INVOCATION_HEADER]}","count":2,"batchVerified":$verified}"""
                    } else if (receipt == "STORED") request.storedReceipt() else return@MockEngine respond(
                        """{"type":"rejected","invocationId":"${request.headers[INVOCATION_HEADER]}","code":"$receipt"}""",
                        HttpStatusCode.BadRequest, headers)
                }
                else -> error("Unexpected request")
            }
            respond(body, headers = headers)
        }
        val result = HttpClient(engine) { install(ContentNegotiation) { json() } }.use { client ->
            VciWalletTestPlanRunner(plan, "suite.example", 443, client,
                conformance = ConformanceInterface("suite.example", 443, client), reportRoot = dir.toString(),
            ).runModule("plan", index, module, mode)
        }
        assertEquals(receipt != null, dispatched)
        assertEquals(id, result.conformanceTestId)
        assertEquals(receipt, result.walletStatus)
        assertEquals(status.takeIf { it == "FINISHED" || it == "INTERRUPTED" }, result.conformanceStatus)
        assertEquals(verdict, result.suiteResult)
        FullPlanEvidence.record("plan", index, module, result, mode, dir.toString())
        ConformanceReportWriter.writeTestPlanResults(VCI_WALLET, listOf(result), reportRoot = dir.toString(),
            producer = plan.producerId, mode = mode)
        val rows = Json.decodeFromString<List<Entry>>(Files.readString(dir.resolve("vci-wallet/results.json")))
        val row = rows.single()
        assertEquals(result.isAccepted(mode = mode), row.accepted)
        assertEquals(result.testName, row.name)
        assertEquals(id, row.testId)
        assertEquals(result.expectedWalletStatus, row.expectedWalletStatus)
        assertEquals(receipt, row.walletStatus)
        assertEquals(result.conformanceStatus, row.suiteStatus)
        assertEquals(verdict, row.suiteResult)
        if (mode == FULL_PLAN) {
            val attempt = attempts(dir, index).single()
            assertEquals(1, attempt.number)
            assertEquals(id, attempt.testId)
            assertEquals(dispatched, attempt.dispatchStarted)
            assertEquals(row.expectedWalletStatus, attempt.expectedWalletStatus)
            assertEquals(receipt, attempt.walletStatus)
            assertEquals(row.suiteStatus, attempt.suiteStatus)
            assertEquals(verdict, attempt.suiteResult)
            val coverage = Json.parseToJsonElement(Files.readString(dir.resolve("coverage/plan/$index.json"))).jsonObject
            assertEquals(JsonPrimitive(id), coverage["testId"])
            assertEquals(module.variant, coverage.getValue("module").jsonObject["variant"])
            assertEquals(JsonPrimitive(row.expectedWalletStatus), coverage["expectedWalletStatus"])
            assertEquals(JsonPrimitive(receipt), coverage["walletStatus"])
            val summary = Files.readString(dir.resolve("vci-wallet/summary.md"))
            assertContains(summary, "| ${row.expectedWalletStatus} | ${receipt.orEmpty()} |")
        } else {
            assertFalse(Files.exists(dir.resolve("attempts")))
            assertFalse(Files.exists(dir.resolve("coverage")))
        }
        Files.walk(dir).use { paths ->
            assertTrue(paths.filter(Files::isRegularFile).noneMatch { "CANARY" in Files.readString(it) })
        }
        return result
    }
}
