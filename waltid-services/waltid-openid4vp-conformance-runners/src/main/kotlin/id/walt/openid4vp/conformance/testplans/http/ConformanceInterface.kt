package id.walt.openid4vp.conformance.testplans.http

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.report.FullPlanEvidence
import id.walt.openid4vp.conformance.report.TerminalLog
import id.walt.openid4vp.conformance.testplans.httpdata.*
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.runner.TestPlanRunner.Companion.baseUrlBuilderSetup
import id.walt.openid4vp.conformance.utils.JsonUtils.lenientJson
import id.walt.openid4vp.conformance.testplans.consoleId
import id.walt.openid4vp.conformance.testplans.consoleOutcome
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.seconds

/**
 * The suite reached `INTERRUPTED` or `FINISHED` while a runner was still waiting for `WAITING`.
 *
 * The message matches the previous [IllegalStateException] so existing logs stay readable. Runners
 * retry only [status] `INTERRUPTED` when the suite log shows a gateway status.
 */
internal class SuiteReachedTerminalBeforeReady(
    val testId: String,
    val status: String,
    val result: String? = null,
) : IllegalStateException(
    "Test $testId reached terminal status $status before it was ready for presentation",
)

internal class ConformanceEvidenceRequired(
    val testId: String,
    val suiteStatus: String,
    val suiteResult: String?,
    observation: String? = null,
    val prompt: TestLogEntry? = null,
) : IllegalStateException(
    "Real result-screen evidence is required for test $testId; full-plan mode does not upload synthetic images" +
        observation?.let { "; $it" }.orEmpty(),
)

class ConformanceInterface(
    val conformanceHost: String,
    val conformancePort: Int,
    client: HttpClient? = null,
) : AutoCloseable {

    private var haipPlan: FullPlanEvidence.HaipPlan? = null
    // The response and gateway checks consume the same log as the evidence writer. Only the
    // current attempt needs the decoded entries, and only its summary belongs in the report.
    private var terminalEntries: Pair<String, List<TestLogEntry>>? = null
    private var issuerPlanId: String? = null

    companion object {
        /**
         * 1x1 PNG used to satisfy the suite's screenshot placeholders in automated runs.
         * See [fulfillPendingImagePlaceholders] for why synthetic evidence is appropriate there.
         */
        /**
         * Polling attempts (roughly seconds) before giving up on a status change.
         *
         * Has to exceed the 30 s the wallet test modules sleep before concluding that a wallet
         * correctly aborted on a bad request - otherwise every negative module times out here
         * instead of being recorded as the pass it is.
         */
        const val DEFAULT_WAIT_ATTEMPTS = 60

        /**
         * Conformance statuses a test never leaves.
         *
         * `INTERRUPTED` is the one that matters in practice: the suite aborts a test, and a poller
         * waiting for `WAITING` would otherwise spin out its whole budget before reporting.
         */
        val TERMINAL_STATUSES = setOf("INTERRUPTED", "FINISHED")

        private const val AUTOMATED_EVIDENCE_IMAGE =
            "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR42mNk" +
                    "AAIAAAoAAv/lxKUAAAAASUVORK5CYII="
    }

    // Use simple HttpClient - relies on javax.net.ssl.trustStore system property
    // set in build.gradle.kts for SSL certificate trust
    val conformanceHttp = client ?: HttpClient {
        followRedirects = false

        defaultRequest {
            url {
                baseUrlBuilderSetup(conformanceHost, conformancePort)
            }
        }
        install(ContentNegotiation) {
            // Tolerate response fields added by newer conformance-suite releases
            json(lenientJson)
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 60_000
            connectTimeoutMillis = 30_000
        }
    }

    /** Get conformance suite version (mostly for healthcheck) */
    suspend fun getServerVersion() =
        conformanceHttp.get("/api/server")
            .body<JsonObject>()["version"]?.jsonPrimitive?.content

    /**
     * Every test module the suite publishes, keyed by module name, with its variant metadata.
     *
     * Used to tell whether a module a plan published actually applies to that plan's variant; the
     * suite does not always get this right on its own. See
     * [id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletModuleApplicability].
     *
     * The response covers every module of every profile (several MB), so callers should fetch it once
     * per run rather than per module.
     */
    suspend fun getAvailableTestModules(): Map<String, AvailableTestModule> =
        conformanceHttp.get("/api/runner/available")
            .conformanceBody<List<AvailableTestModule>>("Read available test modules")
            .mapNotNull { module -> module.testName?.let { it to module } }
            .toMap()

    /**
     * To create a test plan, some parameters already have to be put into the URL
     * This method allows for creation of said URL.
     */
    fun createTestPlanUrlWithConfig(testPlanCreationUrl: ParametersBuilder.() -> Unit) =
        URLBuilder("/api/plan").apply {
            baseUrlBuilderSetup(conformanceHost, conformancePort)
            parameters.apply {
                testPlanCreationUrl.invoke(this)
            }
        }.build()

    /**
     * Create test plan with the configuration supplied in [testPlanCreationConfiguration]
     * and the URL of the [createTestPlanUrlWithConfig] function supplied in [createTestPlanUrl]
     * This method allows for creation of said URL.
     */
    suspend fun createTestPlan(
        createTestPlanUrl: Url,
        testPlanCreationConfiguration: JsonObject,
        evidenceRoot: String = ConformanceReportWriter.DEFAULT_REPORT_ROOT,
    ): CreateTestPlanResponse = createTestPlan(createTestPlanUrl, testPlanCreationConfiguration, evidenceRoot,
        ConformanceExecutionMode.current)

    internal suspend fun createTestPlan(
        createTestPlanUrl: Url,
        testPlanCreationConfiguration: JsonObject,
        evidenceRoot: String,
        mode: ConformanceExecutionMode,
    ): CreateTestPlanResponse {
        haipPlan = null
        terminalEntries = null
        issuerPlanId = null
        val fullPlan = mode == ConformanceExecutionMode.FULL_PLAN
        val server = if (fullPlan) conformanceObject(
            "Check suite version",
            request = { conformanceHttp.get("/api/server") { expectSuccess = false } },
            validate = FullPlanEvidence::requirePinnedSuite,
        ) else null
        val configuration = testPlanCreationConfiguration.withCiOrigin(System.getenv())
        val requestedPlan = createTestPlanUrl.parameters["planName"].orEmpty()
        val issuer = requestedPlan.startsWith("oid4vci-1_0-issuer-")
        return conformanceObject<CreateTestPlanResponse>(
            "Create test plan",
            issuerCreation = IssuerCreation.PLAN.takeIf { issuer },
            request = {
                conformanceHttp.post(createTestPlanUrl) {
                    expectSuccess = false
                    contentType(ContentType.Application.Json)
                    setBody(configuration)
                }
            },
        ) { plan ->
            if (server != null) {
                haipPlan = FullPlanEvidence.write(server, plan, createTestPlanUrl.parameters["variant"], configuration,
                    reportRoot = evidenceRoot, requestedPlan = requestedPlan)
            }
            if (issuer) issuerPlanId = plan.id
        }
    }

    /**
     * To create a test, some parameters already have to be put into the URL
     * This method allows for creation of said URL to create a test.
     */
    fun buildCreateTestUrl(
        testPlanId: String,
        testModule: String,
        variant: JsonObject = JsonObject(emptyMap())
    ) =
        URLBuilder("/api/runner").apply {
            baseUrlBuilderSetup(conformanceHost, conformancePort)
            parameters.apply {
                append("test", testModule)
                append("plan", testPlanId)
                append("variant", variant.toString())
            }
        }.build()

    /**
     * Create a test with configuration URL created with [buildCreateTestUrl] supplied in [createTestUrl]
     */
    suspend fun createTest(createTestUrl: Url): CreateTestResponse {
        terminalEntries = null
        val params = createTestUrl.parameters
        return conformanceObject<CreateTestResponse>(
            "Create test",
            issuerCreation = IssuerCreation.TEST.takeIf { issuerPlanId != null && params["plan"] == issuerPlanId },
            request = { conformanceHttp.post(createTestUrl) { expectSuccess = false } },
        ) { created ->
            haipPlan?.created(params["plan"], params["test"], params["variant"], created)
        }
    }

    /** Get [TestRunResult] for a test referenced by [testId] */
    suspend fun getTestRun(testId: String): TestRunResult =
        conformanceHttp.readConformanceState<TestRunResult>("/api/runner/$testId", "Read test runner state")
            .also { haipPlan?.requireCreated(testId, it.id, it.name) }

    /** Mark a front-channel browser URL as visited, matching the conformance-suite UI behavior. */
    suspend fun markBrowserUrlVisited(testId: String, url: String) {
        val response = conformanceHttp.post("/api/runner/browser/$testId/visit") {
            parameter("url", url)
        }
        if (!response.status.isSuccess()) {
            throw ConformanceOperationException("Mark browser URL visited", "HTTP failure", response.status.value)
        }
    }

    /** Deliver an issuer-initiated credential offer to the endpoint exposed by the conformance suite. */
    suspend fun deliverCredentialOffer(
        credentialOfferEndpoint: String,
        parameterName: String,
        parameterValue: String,
    ) {
        val url = URLBuilder(credentialOfferEndpoint).apply {
            parameters.append(parameterName, parameterValue)
        }.build()

        val response = conformanceHttp.get(url)
        check(!(response.status.value !in 200..299)) {
            "Conformance suite returned ${response.status} while delivering credential offer"
        }
    }

    /** Get [TestRunInfo] for a test referenced by [testId] */
    suspend fun getTestRunInfo(testId: String): TestRunInfo {
        val info = conformanceHttp.readConformanceState<TestRunInfo>("/api/info/$testId", "Read test status")
        val plan = haipPlan ?: return info
        if (plan.observed(testId, info)) {
            val entries = try {
                readTestLog(testId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed read or JSON decoder may include the raw response in its exception.
                null
            }
            val log = TerminalLog.summarize(testId, entries)
            plan.collected(log)
            terminalEntries = testId to if (log.error == null) entries.orEmpty() else emptyList()
        }
        return info
    }

    internal suspend fun recordResult(index: Int, result: TestPlanResult): TestPlanResult {
        val plan = haipPlan ?: return result
        if (plan.needsTerminalInfo(result.conformanceTestId)) {
            // A cancellation (e.g. unsupported request) can occur before a terminal poll.
            try {
                getTestRunInfo(result.conformanceTestId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // No validated terminal instance. Keep the original blocker or fail closed.
            }
        }
        terminalEntries = null
        return plan.recordResult(index, result)
    }

    /** Get the full test log for a test referenced by [testId] */
    suspend fun getTestLog(testId: String): List<TestLogEntry> =
        terminalEntries?.takeIf { it.first == testId }?.second ?: readTestLog(testId)

    private suspend fun readTestLog(testId: String): List<TestLogEntry> =
        conformanceHttp.readConformanceState("/api/log/$testId", "Read test log")

    /**
     * Fill the image placeholder [placeholder] of test [testId] with [imageDataUri].
     *
     * Mirrors what the conformance-suite UI does when a tester uploads a screenshot.
     */
    suspend fun uploadImagePlaceholder(testId: String, placeholder: String, imageDataUri: String) {
        val response = conformanceHttp.post("/api/log/$testId/images/$placeholder") {
            contentType(ContentType.Text.Plain)
            setBody(imageDataUri)
        }
        check(response.status.isSuccess()) {
            "Conformance suite returned ${response.status} while uploading image placeholder $placeholder"
        }
    }

    /**
     * Fill every outstanding image placeholder of test [testId] and return how many were filled.
     *
     * Since conformance-suite release-v5.2.2 the positive OpenID4VP verifier modules stop in
     * `WAITING` after a successful `direct_post` and ask for a screenshot of the verifier's
     * verification result, because deferred verification means the suite cannot decide over HTTP
     * whether the VP Token was accepted. Supplying the evidence is what lets the test finish (with
     * result `REVIEW`); without it an otherwise perfect run just times out.
     *
     * The evidence is synthetic in ordinary CI - there is no verifier UI to
     * capture. The conformance suite's own CI automation does the same thing: it screenshots the
     * suite-served `verification-evidence` page, which is itself labelled "Automated stand-in for
     * the verifier's verification-result screenshot". Full-plan runs never upload images here.
     * A persistent request for real evidence blocks the run.
     */
    suspend fun fulfillPendingImagePlaceholders(testId: String): Int {
        if (ConformanceExecutionMode.current == ConformanceExecutionMode.FULL_PLAN) {
            checkPendingImagePlaceholders(testId)
            return 0
        }
        val pending = getTestLog(testId).filter { it.isPendingUpload }
        return pending.onEach { entry ->
                println("Filling image placeholder for test ${testId.consoleId()}")
                uploadImagePlaceholder(testId, entry.upload!!, AUTOMATED_EVIDENCE_IMAGE)
            }
            .size
    }

    private suspend fun checkPendingImagePlaceholders(testId: String): TestRunInfo? {
        val pending = getTestLog(testId).filter { it.isPendingUpload }.map { it.upload }.toSet()
        if (pending.isEmpty()) return null

        // A wallet error can complete the test while a screenshot is still offered as an
        // alternative. Give the suite one polling interval to process that response.
        delay(1.seconds)
        val observed = getTestRunInfo(testId)
        if (observed.status != "WAITING") return observed

        // Only the same outstanding prompt can block. Completion can race the log read too.
        val stillPending = getTestLog(testId).filter { it.isPendingUpload && it.upload in pending }
        val latest = getTestRunInfo(testId)
        if (stillPending.isNotEmpty() && latest.status == "WAITING") {
            throw ConformanceEvidenceRequired(testId, latest.status, latest.result, prompt = stillPending.singleOrNull())
        }
        return latest
    }

    /**
     * Cancel the test referenced by [testId] (`DELETE /api/runner/{id}`).
     *
     * Every module of a plan shares the plan's `alias`, and the suite only lets one test hold an
     * alias at a time: creating the next module's test kills any predecessor still running, replacing
     * its real outcome with "Stopping test due to alias conflict". Cancelling deliberately once a
     * module is done keeps each module's recorded result its own.
     *
     * The same conflict happens *across jobs* when two CI runs use the same alias on the shared
     * hosted suite. Wallet plan aliases are therefore namespaced per run; see
     * [id.walt.openid4vp.conformance.config.ConformanceSuiteAlias].
     *
     * Best effort - a test that already finished is simply not running any more (404).
     */
    suspend fun cancelTest(testId: String) {
        cancelRunningTest(testId)
    }

    /** A disappearing test may have finished. Only an acknowledged cancellation allows replacing it. */
    internal suspend fun cancelRunningTest(testId: String): Boolean {
        val response = conformanceHttp.delete("/api/runner/$testId")
        if (!response.status.isSuccess() && response.status != HttpStatusCode.NotFound) {
            println("Could not cancel test ${testId.consoleId()}: HTTP ${response.status.value}")
        }
        return response.status.isSuccess()
    }

    /**
     * Wait ([delay]) until the test referenced by [testId] reached the defined status
     * - [shouldBeWaiting] = true: wait until test is in "waiting" state
     * - [shouldBeWaiting] = false: wait until test reaches FINISHED or INTERRUPTED
     *
     * With [fulfillImagePlaceholders] set, CI fills outstanding placeholders while full-plan
     * runs check whether the suite still requires real evidence.
     * See [fulfillPendingImagePlaceholders].
     */
    suspend fun waitForTestStatus(
        testId: String,
        shouldBeWaiting: Boolean,
        fulfillImagePlaceholders: Boolean = false,
        maxAttempts: Int = DEFAULT_WAIT_ATTEMPTS,
    ) = waitForTestStatus(testId, shouldBeWaiting, fulfillImagePlaceholders, maxAttempts, ConformanceExecutionMode.current)

    internal suspend fun waitForTestStatus(
        testId: String,
        shouldBeWaiting: Boolean,
        fulfillImagePlaceholders: Boolean,
        maxAttempts: Int,
        mode: ConformanceExecutionMode,
    ) {
        var counter = 0
        // Give conformance suite time to initialize the test
        delay(2.seconds)

        while (true) {
            counter++

            val testRunInfo = getTestRunInfo(testId)
            println("Current conformance test status: ${testRunInfo.status.consoleOutcome()}")


            if (shouldBeWaiting) {
                if (testRunInfo.status == "WAITING") {
                    break
                }
                // A test that has already reached a terminal state will never become ready, so
                // spinning out the attempt budget only delays the report by a minute per module and
                // then blames the wrong thing ("not ready for presentation"). Fail immediately and
                // name the status actually reached.
                if (testRunInfo.status in TERMINAL_STATUSES) {
                    throw SuiteReachedTerminalBeforeReady(testId, testRunInfo.status, testRunInfo.result)
                }
            } else {
                if (testRunInfo.status in TERMINAL_STATUSES) {
                    break
                }
                if (fulfillImagePlaceholders && testRunInfo.status == "WAITING") {
                    if (mode == ConformanceExecutionMode.FULL_PLAN) {
                        if (checkPendingImagePlaceholders(testId)?.status in TERMINAL_STATUSES) break
                    } else {
                        fulfillPendingImagePlaceholders(testId)
                    }
                }
            }


            if (counter > maxAttempts) {
                val latest = getTestRunInfo(testId)
                if (!shouldBeWaiting && latest.status in TERMINAL_STATUSES) break
                // Name the transition that did not happen. Reporting "not ready for presentation" for
                // both directions blamed the wrong half of the flow for every module that had already
                // been presented to and was only waiting for the suite to reach a verdict.
                val awaited = if (shouldBeWaiting) {
                    "become ready for presentation (status WAITING)"
                } else {
                    "reach FINISHED or INTERRUPTED after being presented to"
                }
                throw IllegalStateException(
                    "Waited for ${counter - 1} tries, but test $testId did not $awaited " +
                            "(last status: ${latest.status})"
                )
            }

            delay(1.seconds)
        }
    }

    override fun close() {
        conformanceHttp.close()
    }
}
