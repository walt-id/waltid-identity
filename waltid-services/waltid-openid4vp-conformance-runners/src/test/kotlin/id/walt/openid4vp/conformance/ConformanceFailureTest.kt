package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Role
import id.walt.openid4vp.conformance.report.FullPlanEvidence
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.http.ConformanceOperationException
import id.walt.openid4vp.conformance.testplans.http.failedPlan
import id.walt.openid4vp.conformance.testplans.http.safeConformanceFailure
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse
import id.walt.openid4vp.conformance.testplans.plans.vci.wallet.VciWalletTestPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletTestPlan
import id.walt.openid4vp.conformance.testplans.runner.TestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.VciWalletTestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.WalletTestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.req.TestPlanConfiguration
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class ConformanceFailureTest {
    @TempDir lateinit var root: Path

    private val configuration = Json.decodeFromString<JsonObject>("""{"key":"SENTINEL-key"}""")
    private val vp = object : WalletTestPlan {
        override val planName = "oid4vp-1final-wallet-haip-test-plan"
        override val description = "VP wallet"
        override val variant = mapOf("vp_profile" to "haip")
        override val axisValues = variant
        override val walletApiUrl = "https://wallet.example"
        override val configuration = this@ConformanceFailureTest.configuration
    }
    private val vci = object : VciWalletTestPlan {
        override val description = "VCI wallet"
        override val variant = mapOf("vci_authorization_code_flow_variant" to "wallet_initiated")
        override val configuration = this@ConformanceFailureTest.configuration
    }
    private val verifier = TestPlanConfiguration(
        testPlanCreationUrl = { append("planName", "verifier") },
        testPlanCreationConfiguration = configuration,
        verificationSessionSetup = CrossDeviceFlowSetup(GeneralFlowConfig()),
    )

    @Test
    fun planHttpErrorDoesNotCreateATestOrPublishResponseData() = runTest {
        checkReports("/api/plan", 422, "Create test plan: HTTP 422, HTTP failure (ConformanceOperationException)")
    }

    @Test
    fun suiteErrorInSuccessfulHttpResponseRemainsABlockedModuleWithDetails() = runTest {
        checkReports("/api/runner", 200, "Create test: HTTP 200, suite error (ConformanceOperationException)")
    }

    @Test
    fun moduleHttpFailureIsNeverInterpretedAsACreatedTest() = runTest {
        checkReports("/api/runner", 503, "Create test: HTTP 503, HTTP failure (ConformanceOperationException)")
    }

    @Test
    fun executionErrorKeepsTheCreatedIdAndStatusWithoutPublishingTheBody() = runTest {
        checkReports("/api/info/test-id", 403, "Read test status: HTTP 403 (ConformanceStateRequestException)")
    }

    @Test
    fun malformedTestInfoKeepsTheOperationAndHttpStatus() = runTest {
        checkReports("/api/info/test-id", 200, "Read test status: HTTP 200, invalid response (JsonConvertException)")
    }

    private suspend fun checkReports(failedPath: String, status: Int, expected: String) {
        val planFailure = failedPath == "/api/plan"
        val created = failedPath == "/api/info/test-id"
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        for ((role, module) in mapOf(
            Role.VP_VERIFIER to "oid4vp-1final-verifier-happy-flow",
            Role.VP_WALLET to "oid4vp-1final-wallet-happy-flow",
            Role.VCI_WALLET to "oid4vci-1_0-wallet-test-happy-flow",
        )) {
            var requests = 0
            var creations = 0
            val client = HttpClient(MockEngine { request ->
                val path = request.url.encodedPath
                if (path == "/api/runner") creations++
                if (path == failedPath) {
                    requests++
                    val body = if (status == 200) """{"error":"not applicable SENTINEL-body","id":"SENTINEL-id"}"""
                    else """{"id":"SENTINEL-id","name":"SENTINEL-name","url":"SENTINEL-url","message":"SENTINEL-body"}"""
                    return@MockEngine respond(body, HttpStatusCode(status, "SENTINEL-status"), headers)
                }
                val body = when (path) {
                    "/api/plan" -> """{"id":"plan","name":"plan","modules":[{"testModule":"$module"}]}"""
                    "/api/runner/available" -> "[]"
                    "/api/runner" -> """{"id":"test-id","name":"$module","url":"https://suite.example/SENTINEL-url"}"""
                    "/api/runner/test-id" -> "{}"
                    else -> error("Unexpected fixture request")
                }
                respond(body, headers = headers)
            }) {
                expectSuccess = true
                install(ContentNegotiation) { json() }
            }
            val suite = ConformanceInterface("suite.example", 443, client)
            val reportRoot = root.resolve(role.directoryName).toString()
            val result = client.use {
                when (role) {
                    Role.VP_VERIFIER -> {
                        val runner = TestPlanRunner(verifier, client, "suite.example", 443, "verifier", suite, client)
                        val results = try {
                            runner.test()
                        } catch (e: ConformanceOperationException) {
                            assertFalse("SENTINEL" in e.stackTraceToString())
                            listOf(e.failedPlan("verifier"))
                        }
                        ConformanceReportWriter.writeTestPlanResults(role, results, "suite.example", 443,
                            reportRoot, producer = "verifier")
                        results.single()
                    }
                    Role.VP_WALLET -> {
                        val runner = WalletTestPlanRunner(vp, client, "suite.example", 443,
                            conformance = suite, reportRoot = reportRoot)
                        if (planFailure) {
                            val failure = assertFailsWith<ConformanceOperationException> { runner.test() }
                            assertFalse("SENTINEL" in failure.stackTraceToString())
                            null
                        } else runner.test().single()
                    }
                    Role.VCI_WALLET -> {
                        val runner = VciWalletTestPlanRunner(vci, "suite.example", 443, client,
                            conformance = suite, reportRoot = reportRoot)
                        val failure = assertFailsWith<IllegalStateException> { runner.test() }
                        assertFalse("SENTINEL" in failure.stackTraceToString())
                        null
                    }
                    else -> error("Unexpected role")
                }
            }
            assertEquals(1, requests)
            assertEquals(if (planFailure) 0 else 1, creations)
            val dir = ConformanceReportWriter.reportDir(role, reportRoot)
            val json = Files.readString(dir.resolve("results.json"))
            val entry = Json.decodeFromString<List<ConformanceReportWriter.Entry>>(json).single()
            assertFalse(entry.accepted)
            assertEquals(if (created) "error" else "blocked", entry.status)
            assertEquals("test-id".takeIf { created }, entry.testId)
            assertEquals(created, entry.logUrl != null)
            for (text in listOf(json, Files.readString(dir.resolve("summary.md")))) {
                assertFalse("SENTINEL" in text)
                assertContains(text, expected)
            }
            if (!planFailure && result != null) {
                assertContains(assertNotNull(result.message), expected)
                // Simulate the evidence gate also finding an unavailable terminal state.
                val row = if (created) result.copy(blockerReason = "Missing terminal suite information") else result
                FullPlanEvidence.record("plan", 0, CreateTestPlanResponse.Module(module), row,
                    ConformanceExecutionMode.FULL_PLAN, reportRoot)
                val coverage = Files.readString(Path.of(reportRoot, "coverage/plan/0.json"))
                assertFalse("SENTINEL" in coverage)
                assertContains(coverage, expected)
                assertContains(coverage, "\"status\": \"blocked\"")
                assertContains(coverage, if (created) "\"testId\": \"test-id\"" else "\"testId\": null")
            }
        }
    }

    @Test
    fun issuerPlanClassifierRetainsOnlyItsControlledCategories() = runTest {
        for ((reason, category) in mapOf(
            "no test modules" to "not applicable",
            "unsupported variant" to "invalid variant",
            "missing credential_offer" to "configuration",
        )) {
            val client = HttpClient(MockEngine {
                respond("""{"error":"$reason SENTINEL-body"}""", HttpStatusCode.BadRequest)
            }) { install(ContentNegotiation) { json() } }
            ConformanceInterface("suite.example", 443, client).use { suite ->
                val url = suite.createTestPlanUrlWithConfig { append("planName", "oid4vci-1_0-issuer-haip-test-plan") }
                val failure = assertFailsWith<ConformanceOperationException> { suite.createTestPlan(url, configuration) }
                assertEquals("Create test plan: HTTP 400, HTTP failure, $category (ConformanceOperationException)",
                    failure.safeConformanceFailure())
            }
        }
    }

    @Test
    fun issuerModuleBlockersRemainScopedToTheIssuerPlan() = runTest {
        val client = HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/api/plan") respond("""{"id":"issuer","name":"issuer"}""")
            else respond("""{"error":"Waiting for SENTINEL-body"}""")
        }) { install(ContentNegotiation) { json() } }
        ConformanceInterface("suite.example", 443, client).use { suite ->
            val url = suite.createTestPlanUrlWithConfig { append("planName", "oid4vci-1_0-issuer-test-plan") }
            val plan = suite.createTestPlan(url, configuration)
            for (id in listOf(plan.id, "another-plan")) {
                val failure = assertFailsWith<ConformanceOperationException> {
                    suite.createTest(suite.buildCreateTestUrl(id, "module"))
                }
                assertEquals(id == plan.id, "waiting" in failure.safeConformanceFailure())
                assertFalse("SENTINEL" in failure.stackTraceToString())
            }
        }
    }

    @Test
    fun invalidJsonAndTransportFailureRetainTheirClassesAndDropNestedMessages() = runTest {
        for (invalidResponse in listOf(true, false)) {
            val client = HttpClient(MockEngine {
                if (!invalidResponse) throw IOException("SENTINEL-transport", IllegalStateException("SENTINEL-cause"))
                respond("SENTINEL-invalid-json")
            })
            ConformanceInterface("suite.example", 443, client).use { suite ->
                val error = assertFailsWith<ConformanceOperationException> {
                    suite.createTest(suite.buildCreateTestUrl("plan", "SENTINEL-url"))
                }
                assertFalse("SENTINEL" in error.stackTraceToString())
                val expected = if (invalidResponse) "Create test: HTTP 200, invalid response (JsonDecodingException)"
                    else "Create test: transport failure (IOException)"
                assertEquals(expected, error.safeConformanceFailure())
            }
        }
    }

    @Test
    fun validCreationAcceptsUnrelatedNestedErrorFields() = runTest {
        val client = HttpClient(MockEngine {
            respond("""{"id":"test-id","name":"module","url":"https://suite.example","extra":{"error":false}}""",
                HttpStatusCode.Created)
        })
        ConformanceInterface("suite.example", 443, client).use { suite ->
            assertEquals("test-id", suite.createTest(suite.buildCreateTestUrl("plan", "module")).id)
        }
    }

    @Test
    fun cancellationIsPropagated() = runTest {
        val client = HttpClient(MockEngine { throw CancellationException("cancel") })
        ConformanceInterface("suite.example", 443, client).use { suite ->
            assertFailsWith<CancellationException> { suite.createTest(suite.buildCreateTestUrl("plan", "module")) }
        }
    }
}
