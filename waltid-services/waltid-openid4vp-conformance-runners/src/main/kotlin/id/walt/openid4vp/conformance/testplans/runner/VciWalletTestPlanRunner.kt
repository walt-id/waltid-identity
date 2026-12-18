package id.walt.openid4vp.conformance.testplans.runner

import id.walt.openid4vp.conformance.adapter.observedSdkIssuanceOutcome
import id.walt.openid4vp.conformance.config.ConformanceConfig
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.report.FullPlanAttempts
import id.walt.openid4vp.conformance.testplans.http.SuiteReachedTerminalBeforeReady
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.consoleId
import id.walt.openid4vp.conformance.testplans.consoleOutcome
import id.walt.openid4vp.conformance.testplans.consoleProfileValue
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.http.ConformanceEvidenceRequired
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.plans.vci.wallet.VciWalletTestPlan
import id.walt.openid4vp.conformance.testplans.plans.vci.wallet.VciWalletModuleApplicability
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Executes VCI wallet conformance test plans through the local wallet adapter.
 *
 * ## Flow
 *
 * 1. Create test plan on conformance suite (suite acts as issuer)
 * 2. Get list of test modules
 * 3. For each module:
 *    a. Start module (conformance suite calls the adapter credential-offer endpoint)
 *    b. Follow authorization redirects when needed
 *    c. Start issuance through the adapter
 *    d. Adapter completes the OAuth callback and credential fetch
 *    e. Poll for result
 * 4. Collect and return results
 *
 * @param testPlan Test plan configuration
 * @param conformanceHost Conformance suite hostname
 * @param conformancePort Conformance suite port
 * @param walletHttpClient HTTP client for wallet adapter calls
 * @param walletAdapterUrl Wallet adapter base URL
 */
class VciWalletTestPlanRunner(
    val testPlan: VciWalletTestPlan,
    val conformanceHost: String,
    val conformancePort: Int,
    val walletHttpClient: HttpClient,
    val walletAdapterUrl: String = "http://127.0.0.1:7007",
    private val conformance: ConformanceInterface = ConformanceInterface(conformanceHost, conformancePort),
    private val reportRoot: String = ConformanceReportWriter.DEFAULT_REPORT_ROOT,
) {

    /**
     * Execute the test plan and return results.
     */
    suspend fun test(
        requiredModules: Set<String> = emptySet(),
        requiredVariant: Map<String, String> = emptyMap(),
    ): List<TestPlanResult> {
        require(ConformanceExecutionMode.current != ConformanceExecutionMode.FULL_PLAN ||
            (requiredModules.isEmpty() && requiredVariant.isEmpty())) {
            "Full-plan mode forbids wallet module/variant slices"
        }
        printHeader()

        val results = mutableListOf<TestPlanResult>()
        var failure: Throwable? = null
        try {
            // Create test plan
            val createResponse = createTestPlan()
            val testPlanId = createResponse.id
            println("Test plan created: ${testPlanId.consoleId()}")

            // Get modules
            val missing = requiredModules - createResponse.modules.map { it.testModule }.toSet()
            check(missing.isEmpty()) { "Required wallet modules are absent from the pinned suite: $missing" }
            val modules = createResponse.modules.filter { module ->
                (requiredModules.isEmpty() || module.testModule in requiredModules) && requiredVariant.all { (name, value) ->
                    (module.variant[name]?.jsonPrimitive?.content ?: testPlan.variant[name]) == value
                }
            }
            check((requiredModules - modules.map { it.testModule }.toSet()).isEmpty()) {
                "Required wallet module variant is absent from the pinned suite: $requiredVariant"
            }
            println("Test modules: ${modules.size}")
            modules.forEach { println("   - ${it.testModule.consoleId()}") }
            println()

            modules.forEachIndexed { index, module ->
                println("[${index + 1}/${modules.size}] Running: ${module.testModule.consoleId()}")
                val skip = VciWalletModuleApplicability.skipReason(module.testModule,
                    fullPlan = ConformanceExecutionMode.current == ConformanceExecutionMode.FULL_PLAN,
                    explicitlySelected = requiredModules.isNotEmpty(),
                    deferred = (module.variant["vci_credential_issuance_mode"]?.jsonPrimitive?.content
                        ?: testPlan.variant["vci_credential_issuance_mode"]) == "deferred")
                val result = (if (skip != null) TestPlanResult(
                    conformanceTestId = "N/A", conformanceResult = "SKIPPED", walletStatus = "SKIPPED", skipReason = skip,
                ) else runModule(testPlanId, index, module)).copy(testName = "${testPlan.producerId}/${module.testModule}")
                results.add(conformance.recordResult(index, result))
                println("   Status: ${result.conformanceResult.consoleOutcome()}")
                println()
            }
        } catch (e: Throwable) {
            failure = e
            if (results.isEmpty()) {
                results += TestPlanResult(
                    testName = testPlan.producerId,
                    conformanceTestId = "N/A",
                    conformanceResult = "ERROR",
                    walletStatus = "ERROR",
                    errorMessage = e.message ?: e.toString(),
                )
            }
        }

        val namedResults = results.mapIndexed { index, result ->
            result.copy(
                testName = result.testName.takeIf { it != "unknown" }
                    ?: "${testPlan.description}#${index + 1}"
            )
        }
        ConformanceReportWriter.writeTestPlanResults(
            role = ConformanceReportWriter.Role.VCI_WALLET,
            results = namedResults,
            conformanceHost = conformanceHost,
            conformancePort = conformancePort,
            producer = testPlan.producerId,
            reportRoot = reportRoot,
        )
        failure?.let { throw it }
        printSummary(namedResults)
        ConformanceReportWriter.failIfNeededFromTestPlanResults(
            role = ConformanceReportWriter.Role.VCI_WALLET,
            results = namedResults,
        )
        return namedResults
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Test Execution
    // ─────────────────────────────────────────────────────────────────────────────

    private suspend fun createTestPlan(): id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse {
        val variantJson = Json.encodeToString(testPlan.variant)

        println("Creating test plan...")

        val url = conformance.createTestPlanUrlWithConfig {
            append("planName", testPlan.planName)
            append("variant", variantJson)
        }

        return conformance.createTestPlan(url, testPlan.configuration, reportRoot)
    }

    internal suspend fun runModule(
        testPlanId: String,
        index: Int,
        module: id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module,
        mode: ConformanceExecutionMode = ConformanceExecutionMode.current,
    ): TestPlanResult {
        if (mode == ConformanceExecutionMode.FULL_PLAN) {
            return FullPlanAttempts(testPlanId, index, reportRoot).run(conformance, "${testPlan.producerId}/${module.testModule}") {
                runModuleOnce(testPlanId, module, it)
            }
        }

        // Ordinary CI retains its existing tunnel retry policy.
        val first = runModuleOnce(testPlanId, module)
        if (!interruptedByGateway(first)) return first
        cancelQuietly(first.conformanceTestId)
        println(
            "   Retrying ${module.testModule.consoleId()} once: the suite interrupted it after a gateway status from the tunnel",
        )
        return runModuleOnce(testPlanId, module)
    }

    private suspend fun runModuleOnce(
        testPlanId: String,
        module: id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module,
        history: FullPlanAttempts? = null,
    ): TestPlanResult {
        var testId: String? = null
        try {
            return runModuleAttempt(testPlanId, module, history) { testId = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SuiteReachedTerminalBeforeReady) {
            throw e
        } catch (e: Exception) {
            testId?.let { cancelQuietly(it) }
            return TestPlanResult(
                testName = "${testPlan.producerId}/${module.testModule}",
                conformanceTestId = testId ?: "N/A",
                blockerReason = if (testId == null) "Suite did not create a test instance" else null,
                conformanceResult = "ERROR",
                walletStatus = "ERROR",
                errorMessage = e.message ?: e.toString(),
            )
        }
    }

    private suspend fun interruptedByGateway(result: TestPlanResult): Boolean {
        if (!result.conformanceStatus.equals("INTERRUPTED", ignoreCase = true)) return false
        val testId = result.conformanceTestId.takeIf { it.isNotBlank() } ?: return false
        val log = try {
            conformance.getTestLog(testId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("   Could not read the suite log before a tunnel retry (${e::class.simpleName})")
            return false
        }
        return ConformanceTransportRetry.interruptedByGateway(result.conformanceStatus, log)
    }

    private suspend fun cancelQuietly(testId: String) {
        if (testId.isBlank()) return
        try {
            conformance.cancelTest(testId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("   Could not cancel test before retry (${e::class.simpleName})")
        }
    }

    private suspend fun runModuleAttempt(
        testPlanId: String,
        module: id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module,
        history: FullPlanAttempts?,
        rememberTestId: (String) -> Unit,
    ): TestPlanResult {
        // Start test with variant
        val variantJson = module.variant.takeIf { it.isNotEmpty() } ?: JsonObject(emptyMap())

        val createTestUrl = conformance.buildCreateTestUrl(testPlanId, module.testModule, variantJson)
        val createTestResponse = conformance.createTest(createTestUrl)
        val testId = createTestResponse.id
        rememberTestId(testId)
        history?.created(testId)

        println("   Test ID: ${testId.consoleId()}")

        val sdkSession = module.testModule.startsWith("fapi2-security-profile-final-client-test-") ||
            (testPlan.grantType == "authorization_code" && testPlan.authFlowVariant == "wallet_initiated")
        val walletResponse = if (module.testModule.startsWith("fapi2-security-profile-final-client-test-") ||
            (testPlan.grantType == "authorization_code" && testPlan.authFlowVariant == "wallet_initiated")) {
            var issuer: String? = null
            repeat(OFFER_POLL_ATTEMPTS) {
                if (issuer == null) {
                    val info = conformance.getTestRunInfo(testId)
                    if (history != null) info.requireNonTerminal(testId)
                    if (info.status == "WAITING") {
                        issuer = conformance.getTestRun(testId).exposed["credential_issuer"]?.jsonPrimitive?.content
                    }
                    if (issuer == null) delay(POLL_INTERVAL_MILLISECONDS)
                }
            }
            checkNotNull(issuer) { "VCI module did not expose a credential issuer" }
            val offer = if (testPlan.authFlowVariant == "wallet_initiated") null else
                conformance.getTestRun(testId).getBrowserUrls().firstOrNull()
            history?.dispatch()
            walletHttpClient.post(ConformanceConfig.VCI_WALLET_CONTROL_URL + ConformanceConfig.VCI_WALLET_SESSION_PATH) {
                parameter("credential_issuer", issuer)
                offer?.let { parameter("offer_url", it) }
                parameter("format", testPlan.credentialFormat)
                parameter("batch", module.testModule.endsWith("-batch-credential-issuance"))
            }
        } else deliverCredentialOfferToWallet(testId, module.testModule.endsWith("-batch-credential-issuance"), history)
        val observedWalletStatus = if (sdkSession) observedSdkIssuanceOutcome(walletResponse)
            else if (walletResponse.status.isSuccess()) "STORED" else "ERROR"
        history?.observedWallet(observedWalletStatus)
        println("   Adapter response: HTTP ${walletResponse.status.value}, wallet=${observedWalletStatus.consoleOutcome()}")
        println()

        val maxAttempts = MODULE_POLL_ATTEMPTS
        var attempts = 0

        while (attempts < maxAttempts) {
            delay(POLL_INTERVAL_MILLISECONDS)
            attempts++

            val testInfo = conformance.getTestRunInfo(testId)
            if (testInfo.status == "WAITING") {
                try {
                    conformance.fulfillPendingImagePlaceholders(testId)
                } catch (e: ConformanceEvidenceRequired) {
                    conformance.cancelTest(testId)
                    return TestPlanResult(
                        conformanceTestId = testId,
                        conformanceStatus = testInfo.status,
                        conformanceResult = testInfo.result,
                        walletStatus = observedWalletStatus,
                        blockerReason = "Actual wallet UI evidence is required; observed SDK outcome: $observedWalletStatus",
                    )
                }
            }

            if (testInfo.status == "INTERRUPTED") {
                // An interrupted module did not finish its checks. WARNING here is usually TLS plus
                // a cancelled wait, not a completed pass - do not map it the way FINISHED WARNING is.
                val result = testInfo.result ?: "UNKNOWN"
                return TestPlanResult(
                    conformanceTestId = testId,
                    conformanceStatus = testInfo.status,
                    conformanceResult = result,
                    walletStatus = result,
                    errorMessage = "Suite interrupted this module",
                )
            }

            if (testInfo.status == "FINISHED") {
                val result = testInfo.result ?: "UNKNOWN"
                // The suite reports SKIPPED for a module it decided not to exercise - typically an
                // optional feature this wallet does not advertise. That is not a wallet failure, and
                // counting it as one made a clean run read as "6 passed, 6 failed".
                // WARNING/REVIEW are mapped the same way as OpenID4VP verifier REVIEW: Cloudflare
                // Quick Tunnels cannot satisfy EnsureIncomingTls12/13, so TLS-only WARNING must not
                // fail the row or fill the GitHub Error column.
                val skipped = result == "SKIPPED"
                val outcomeFailure = VciWalletModuleApplicability.walletOutcomeFailure(module.testModule, observedWalletStatus)
                val walletStatus = when {
                    skipped -> "SKIPPED"
                    outcomeFailure != null -> "FAILED"
                    result == "PASSED" || result == "WARNING" || result == "REVIEW" -> "PASSED"
                    else -> result
                }
                return TestPlanResult(
                    conformanceTestId = testId,
                    conformanceStatus = testInfo.status,
                    conformanceResult = result,
                    walletStatus = walletStatus,
                    skipReason = "Suite skipped this module".takeIf { skipped },
                    errorMessage = if (!skipped && walletStatus != "PASSED") {
                        outcomeFailure ?: "Test finished: $result"
                    } else null
                )
            }

            if (testInfo.status == "WAITING" && attempts % 20 == 0) {
                println("   Status: WAITING")
            }
        }

        // Every module of a plan shares the plan alias and the suite allows one holder at a time, so a
        // module left running is killed by the next one with "Stopping test due to alias conflict" -
        // overwriting the real reason it stalled. Cancel deliberately so this module keeps its own
        // diagnosis and the next one starts from a clean alias.
        conformance.cancelTest(testId)

        return TestPlanResult(
            conformanceTestId = testId,
            conformanceResult = "TIMEOUT",
            walletStatus = observedWalletStatus,
            errorMessage = "Module did not complete within ${MODULE_POLL_ATTEMPTS * POLL_INTERVAL_MILLISECONDS / 1000} seconds; wallet outcome: $observedWalletStatus"
        )
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Output Formatting
    // ─────────────────────────────────────────────────────────────────────────────

    private fun printHeader() {
        println()
        println("═".repeat(80))
        println(" VCI Wallet Test Plan: ${testPlan.planName.consoleId()}")
        println("═".repeat(80))
        println("  Format: ${testPlan.credentialFormat.consoleProfileValue()}")
        println("  Grant: ${testPlan.grantType.consoleProfileValue()}")
        println("  Sender: ${testPlan.senderConstraint.consoleProfileValue()}")
        println("  Client Auth: ${testPlan.clientAuthType.consoleProfileValue()}")
        println()
    }

    private fun printSummary(results: List<TestPlanResult>) {
        println()
        println("═".repeat(80))
        println(" Results")
        println("═".repeat(80))

        val full = ConformanceExecutionMode.current == ConformanceExecutionMode.FULL_PLAN
        val passed = results.count { if (full) it.isAccepted() else it.conformanceResult == "PASSED" }
        val failed = results.count { it.conformanceResult == "FAILED" }
        val errors = results.count { it.conformanceResult == "ERROR" }
        val timeouts = results.count { it.conformanceResult == "TIMEOUT" }

        println("  Total: ${results.size}")
        println("  Passed: $passed")
        if (full) println("  Blocked: ${results.count { it.blockerReason != null }}")
        if (failed > 0) println("  Failed: $failed")
        if (errors > 0) println("  Errors: $errors")
        if (timeouts > 0) println("  Timeouts: $timeouts")
        println()

        results.forEachIndexed { i, result ->
            val icon = if (full && !result.isAccepted()) "✗" else when (result.conformanceResult) {
                "PASSED" -> "✓"
                "FAILED" -> "✗"
                "ERROR" -> "!"
                "TIMEOUT" -> "⏱"
                else -> "?"
            }
            println("  [$i] $icon ${result.conformanceTestId.consoleId()}: ${result.conformanceResult.consoleOutcome()}")
        }

        println("═".repeat(80))
    }

    private fun TestRunInfo.requireNonTerminal(testId: String) {
        if (status in ConformanceInterface.TERMINAL_STATUSES) {
            throw SuiteReachedTerminalBeforeReady(testId, status, result)
        }
    }

    /**
     * Hand the suite's credential offer to the wallet.
     *
     * The suite publishes the offer as an `openid-credential-offer://` deep link for a human to open;
     * nothing happens until someone does, which is why an automated run otherwise just times out.
     * Forwarding the offer parameter to the adapter is what a user tapping that link would achieve.
     */
    private suspend fun deliverCredentialOfferToWallet(testId: String, batch: Boolean, history: FullPlanAttempts?): HttpResponse {
        // Poll for the offer URL rather than for a status: the authorization-code grant parks the test
        // in WAITING, but the pre-authorized code grant does not, so waiting on WAITING would time out
        // for a perfectly healthy pre-auth run.
        // A plain loop rather than repeat {}: `return@repeat` continues with the next iteration
        // instead of leaving the loop, so the previous version always polled the full budget and
        // could overwrite an offer it had already found with a later empty read.
        var offerUrl: String? = null
        var attempt = 0
        while (offerUrl == null && attempt < OFFER_POLL_ATTEMPTS) {
            if (history != null) conformance.getTestRunInfo(testId).requireNonTerminal(testId)
            offerUrl = conformance.getTestRun(testId).getBrowserUrls().firstOrNull()
            if (offerUrl == null) delay(POLL_INTERVAL_MILLISECONDS)
            attempt++
        }
        val resolvedOfferUrl = offerUrl
            ?: error("Conformance suite published no credential offer URL to hand to the wallet")

        // Parsed by hand rather than with Url(): the deep link uses a custom scheme.
        val parameters = parseQueryString(resolvedOfferUrl.substringAfter('?', ""))
        val (parameterName, parameterValue) = OFFER_PARAMETER_NAMES
            .firstNotNullOfOrNull { name -> parameters[name]?.let { name to it } }
            ?: error("Credential offer URL carries none of $OFFER_PARAMETER_NAMES")

        // POSTed with the wallet's own client: POST /credential-offer is the adapter's programmatic
        // entry point (GET renders a page for a human), and the conformance client pins its host and
        // protocol to the suite via defaultRequest, so it cannot address the adapter at all.
        println("   Delivering $parameterName to the wallet adapter")
        history?.dispatch()
        return walletHttpClient.post("$walletAdapterUrl/credential-offer") {
            parameter(parameterName, parameterValue)
            parameter("grant_type", testPlan.grantType)
            parameter("batch", batch)
        }
    }

    private companion object {
        /** Offer delivery is either by value or by reference, per OpenID4VCI 1.0. */
        val OFFER_PARAMETER_NAMES = listOf("credential_offer", "credential_offer_uri")

        /** ~15s of polling for the suite to publish its credential offer URL. */
        const val OFFER_POLL_ATTEMPTS = 30

        const val POLL_INTERVAL_MILLISECONDS = 500L

        /**
         * Safety net for a module that never reaches a verdict, at [POLL_INTERVAL_MILLISECONDS] each.
         *
         * A healthy module finishes in seconds - the whole four-module authorization-code plan runs in
         * about 13 s. This budget only matters when a module stalls, and the previous 5 minutes made a
         * fully stalling plan cost 20 minutes and the 22-module HAIP plan over an hour.
         *
         * Not lowered further than 90 s because the suite deliberately waits before deciding some
         * modules: `maxWaitForNotificationSeconds` is 20 s by default, and the plan configuration
         * grants the suite `waitTimeoutSeconds` to wait for the wallet. Cutting below those would
         * report a timeout for a module that was about to reach a legitimate verdict.
         */
        const val MODULE_POLL_ATTEMPTS = 180
    }

}
