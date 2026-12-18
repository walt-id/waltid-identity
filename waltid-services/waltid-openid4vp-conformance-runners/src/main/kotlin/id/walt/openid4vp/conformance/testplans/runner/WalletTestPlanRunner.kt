package id.walt.openid4vp.conformance.testplans.runner

import id.walt.openid4vp.conformance.adapter.HttpWalletOutcome
import id.walt.openid4vp.conformance.adapter.VpWalletHttpObserver
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.FullPlanAttempts
import id.walt.openid4vp.conformance.testplans.consoleId
import id.walt.openid4vp.conformance.testplans.consoleOutcome
import id.walt.openid4vp.conformance.testplans.http.ConformanceEvidenceRequired
import id.walt.openid4vp.conformance.testplans.http.asConformanceFailure
import id.walt.openid4vp.conformance.testplans.http.failedPlan
import id.walt.openid4vp.conformance.testplans.http.safeConformanceFailure
import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.http.SuiteReachedTerminalBeforeReady
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunResult
import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletModuleApplicability
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletTestPlan
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import io.ktor.http.Url
import io.ktor.http.ContentType
import io.ktor.http.contentType
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import id.waltid.openid4vp.wallet.UnsupportedDcApiProtocolException

/**
 * Executes a single wallet conformance test plan
 *
 * Flow:
 * 1. Create test plan on conformance suite
 * 2. Get list of test modules from create response
 * 3. For each module:
 *    a. Create test instance (via /api/runner)
 *    b. Wait for WAITING state
 *    c. Trigger wallet to process authorization request
 *    d. Wait for completion
 *    e. Get result
 * 4. Collect and return results
 */
class WalletTestPlanRunner(
    val testPlan: WalletTestPlan,
    val conformanceHttp: HttpClient,
    val conformanceHost: String,
    val conformancePort: Int,
    private val dcApiPresent: (suspend (String, JsonObject, String) -> DcApiCredentialResponse)? = null,
    private val conformance: ConformanceInterface = ConformanceInterface(conformanceHost, conformancePort),
    private val reportRoot: String = ConformanceReportWriter.DEFAULT_REPORT_ROOT,
    private val httpWallet: VpWalletHttpObserver = VpWalletHttpObserver(),
) {

    /**
     * Execute the test plan and return results
     */
    suspend fun test(): List<TestPlanResult> {
        println()
        println("=".repeat(80))
        println("VP Wallet Test Plan: ${testPlan.planName.consoleId()}")
        println("=".repeat(80))
        println("  HAIP: ${testPlan.isHAIP}")
        println("  Encrypted response: ${testPlan.requiresEncryptedResponse}")
        println("  Signed request: ${testPlan.requiresSignedRequest}")
        println()

        val results = mutableListOf<TestPlanResult>()
        var failure: Throwable? = null
        try {
            // Create test plan (response includes modules)
            val planResponse = createTestPlan()
            val testPlanId = planResponse.id
            println("Test plan created: ${testPlanId.consoleId()}")

            // Get test modules from create response
            val modules = planResponse.modules
            println("Test modules: ${modules.size}")
            modules.forEach { println("   - ${it.testModule.consoleId()}") }
            println()

            // Fetched once per plan: the suite publishes some modules for variants its own applicability
            // rules exclude, and running those produces failures that say nothing about the wallet.
            val moduleMetadata = conformance.getAvailableTestModules()

            // Run each module
            modules.forEachIndexed { index, module ->
                println("[${index + 1}/${modules.size}] Running module: ${module.testModule.consoleId()}")

                val inapplicable = WalletModuleApplicability.inapplicableReason(
                    testModule = module.testModule,
                    moduleMetadata = moduleMetadata[module.testModule],
                    variantSelection = testPlan.axisValues + module.variant.mapValues { it.value.jsonPrimitive.content },
                )
                val result = if (inapplicable != null) {
                    println("   Skipped: not applicable to this variant")
                    TestPlanResult(
                        testName = "${testPlan.producerId}/${module.testModule}",
                        conformanceTestId = "N/A",
                        skipReason = "Not applicable to this variant: $inapplicable",
                    )
                } else {
                    runModuleRetryingTransport(testPlanId, index, module)
                }
                val qualified = if (testPlan.axisValues["response_mode"] == "dc_api.jwt") result.copy(
                    testName = "${testPlan.producerId}/${module.testModule}/${module.variant.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value.jsonPrimitive.content}" }}",
                ) else result
                results.add(conformance.recordResult(index, qualified))

                println("   Result: ${result.walletStatus.consoleOutcome()}")
                println()
            }
        } catch (e: Exception) {
            failure = e.asConformanceFailure("Run test plan")
            results += failure.failedPlan(testPlan.producerId)
        }

        val namedResults = results.mapIndexed { index, result ->
            result.copy(
                testName = result.testName.takeIf { it != "unknown" }
                    ?: "${testPlan.description}#${index + 1}"
            )
        }
        ConformanceReportWriter.writeTestPlanResults(
            role = ConformanceReportWriter.Role.VP_WALLET,
            results = namedResults,
            conformanceHost = conformanceHost,
            conformancePort = conformancePort,
            producer = testPlan.producerId,
            expectRejection = testPlan.expectRejection,
            reportRoot = reportRoot,
        )
        failure?.let { throw it }
        printSummary(namedResults)

        return namedResults
    }

    /**
     * Create test plan on conformance suite.
     * Returns the full response which includes the modules list.
     */
    private suspend fun createTestPlan(): CreateTestPlanResponse {
        val variantJson = Json.encodeToString(testPlan.variant)

        val createTestPlanUrl = conformance.createTestPlanUrlWithConfig {
            append("planName", testPlan.planName)
            append("variant", variantJson)
        }

        // POST /api/plan takes the test configuration as the raw request body (TestPlanApi
        // .createTestPlan(@RequestBody JsonObject config)). Wrapping it in another object makes the
        // suite store an empty configuration and every module then fails on missing config fields.
        return conformance.createTestPlan(createTestPlanUrl, testPlan.configuration, reportRoot)
    }

    internal suspend fun runModuleRetryingTransport(
        testPlanId: String,
        index: Int,
        module: CreateTestPlanResponse.Module,
        mode: ConformanceExecutionMode = ConformanceExecutionMode.current,
    ): TestPlanResult {
        if (mode == ConformanceExecutionMode.FULL_PLAN) {
            return FullPlanAttempts(testPlanId, index, reportRoot).run(conformance, "${testPlan.producerId}/${module.testModule}") {
                runModule(testPlanId, module, it)
            }
        }

        // Ordinary CI retains its existing tunnel retry policy.
        var attempt = 0
        while (true) {
            attempt++
            try {
                val result = runModule(testPlanId, module)
                val reset = result.conformanceResult == "ERROR" &&
                    result.errorMessage?.contains("connection reset", ignoreCase = true) == true
                if (attempt == 1 && reset) {
                    println("   Retrying ${module.testModule.consoleId()} once after a connection reset")
                    continue
                }
                return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: SuiteReachedTerminalBeforeReady) {
                if (attempt == 1 && interruptedBeforeReadyByGateway(e)) {
                    println(
                        "   Retrying ${module.testModule.consoleId()} once: the suite interrupted it before " +
                            "WAITING after a gateway status from the tunnel",
                    )
                    continue
                }
                return TestPlanResult(
                    testName = "${testPlan.producerId}/${module.testModule}",
                    conformanceTestId = e.testId,
                    conformanceStatus = e.status,
                    conformanceResult = e.result,
                    expectedWalletStatus = expectedWalletStatus(module.testModule),
                    errorMessage = e.safeConformanceFailure("Wait for test readiness"),
                )
            }
        }
    }

    private suspend fun interruptedBeforeReadyByGateway(error: SuiteReachedTerminalBeforeReady): Boolean {
        val log = try {
            conformance.getTestLog(error.testId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("   Could not read the suite log before a tunnel retry (${e::class.simpleName})")
            return false
        }
        return ConformanceTransportRetry.interruptedBeforeReadyByGateway(error, log)
    }

    /**
     * Run a single test module.
     * Uses the same API pattern as verifier tests: buildCreateTestUrl + createTest.
     */
    private suspend fun runModule(
        testPlanId: String,
        module: CreateTestPlanResponse.Module,
        attempts: FullPlanAttempts? = null,
    ): TestPlanResult {
        val moduleId = module.testModule
        // Held outside the try so a failure still reports the suite's test id: recording the module
        // name instead produced report rows whose log link pointed at a test that does not exist,
        // making exactly the failures that need investigating the ones that could not be investigated.
        var testId: String? = null
        var observedWalletStatus: String? = null
        var httpBlocker: String? = null
        var localRejection = false

        try {
            // Create test instance for this module (same API as verifier tests)
            val createTestUrl = conformance.buildCreateTestUrl(testPlanId, module.testModule, module.variant)

            val createTestResponse = conformance.createTest(createTestUrl)
            testId = createTestResponse.id
            attempts?.created(testId)
            println("   Test ID: ${testId.consoleId()}")

            // Wait for test to be ready (WAITING state)
            conformance.waitForTestStatus(testId, shouldBeWaiting = true)

            // The suite publishes a browser interaction for the wallet. For HTTP, verify the
            // registered endpoint before handing its query to this run's local adapter.
            val testRunResult = conformance.getTestRun(testId)
            if (testPlan.axisValues["response_mode"] == "dc_api.jwt") {
                attempts?.dispatch()
                observedWalletStatus = deliverDcApiRequest(testRunResult, module.variant.getValue("request_method").jsonPrimitive.content)
            } else {
                check(testRunResult.id == testId && testRunResult.name == moduleId)
                val requestUrl = testRunResult.getBrowserUrls().single()
                val adapter = Url(testPlan.walletApiUrl)
                val target = Url(requestUrl)
                check(target.sameOriginAs(adapter) && target.encodedPath == adapter.encodedPath && target.fragment.isEmpty()) {
                    "Unexpected wallet authorization endpoint"
                }
                println("   Delivering authorization request to the wallet")

                attempts?.dispatch()
                val outcome = httpWallet.deliver(conformanceHttp, requestUrl)
                val transmission = (outcome as? HttpWalletOutcome.Transmission)?.result
                localRejection = outcome == HttpWalletOutcome.LocalRejection
                observedWalletStatus = when {
                    localRejection -> "REJECTED"
                    transmission?.transmissionSuccess == true -> "DELIVERED"
                    transmission?.transmissionSuccess == false -> "DELIVERY_FAILED"
                    else -> null
                }
                if (observedWalletStatus == null) {
                    httpBlocker = "No matching Wallet2 presentation result or typed validation rejection"
                }
                observedWalletStatus?.let { attempts?.observedWallet(it) }
                conformance.markBrowserUrlVisited(testId, requestUrl)

                // Only open a redirect from the confirmed Wallet2 transmission. An adapter error
                // body or an untrusted verifier must never steer the runner's browser.
                if (transmission?.transmissionSuccess == true) {
                    transmission.redirectTo?.let { openWalletRedirect(it) }
                }
            }

            // A protocol response can retire a screenshot prompt. The suite decides whether
            // evidence is still required, independently of the observed wallet action.
            conformance.waitForTestStatus(testId, shouldBeWaiting = false, fulfillImagePlaceholders = true)

            // Get final result from test info
            val testInfo = conformance.getTestRunInfo(testId)

            // Wallet2 reports a successful transmission for a delivered OAuth error too.
            // Read the actual response fields observed at the suite endpoint before classifying it.
            if (observedWalletStatus == "DELIVERED" || localRejection) {
                val response = try {
                    conformance.getTestLog(testId).observedWalletResponse(testId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    println("   Could not read wallet response evidence (${e::class.simpleName})")
                    null
                }
                when {
                    localRejection -> if (response != WalletResponse.NONE) {
                        httpBlocker = "Missing or conflicting suite evidence for a local Wallet2 rejection"
                    }
                    response == WalletResponse.PRESENTED || response == WalletResponse.REJECTED -> {
                        observedWalletStatus = response.name
                        attempts?.observedWallet(observedWalletStatus)
                    }
                    else -> httpBlocker = "No unambiguous presentation or error in this test's response log"
                }
            }

            return TestPlanResult(
                testName = "${testPlan.producerId}/$moduleId",
                conformanceTestId = testId,
                conformanceStatus = testInfo.status,
                conformanceResult = testInfo.result,
                walletStatus = observedWalletStatus,
                expectedWalletStatus = expectedWalletStatus(moduleId),
                blockerReason = httpBlocker,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SuiteReachedTerminalBeforeReady) {
            throw e
        } catch (e: Exception) {
            val id = testId
            if (id != null) {
                try {
                    conformance.cancelTest(id)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (cancel: Exception) {
                    println("   Could not cancel test before the next module (${cancel::class.simpleName})")
                }
            }
            return TestPlanResult(
                testName = "${testPlan.producerId}/$moduleId",
                conformanceTestId = id ?: "N/A",
                conformanceStatus = (e as? ConformanceEvidenceRequired)?.suiteStatus,
                conformanceResult = when (e) {
                    is ConformanceEvidenceRequired -> e.suiteResult
                    is UnsupportedDcApiProtocolException -> null
                    else -> "ERROR"
                },
                walletStatus = observedWalletStatus,
                expectedWalletStatus = expectedWalletStatus(moduleId),
                blockerReason = if (id == null) "Suite did not create a test instance" else when (e) {
                    is ConformanceEvidenceRequired -> listOfNotNull(e.message, httpBlocker).joinToString(". ")
                    is UnsupportedDcApiProtocolException -> "Wallet SDK does not support this DC API protocol"
                    else -> httpBlocker
                },
                errorMessage = e.safeConformanceFailure(if (id == null) "Create test" else "Run test"),
            )
        }
    }

    private fun expectedWalletStatus(moduleId: String): String =
        if (testPlan.expectRejection || moduleId.startsWith("oid4vp-1final-wallet-negative-test-")) "REJECTED"
        else "PRESENTED"

    /** Relay suite data to the real SDK; emulate only the browser/platform transport boundary. */
    internal suspend fun deliverDcApiRequest(run: TestRunResult, requestMethod: String): String {
        val interaction = run.getBrowserApiRequests().single()
        val submit = Url(interaction.submitUrl)
        val suite = Url("https://$conformanceHost:$conformancePort")
        require(submit.protocol == suite.protocol && submit.host == suite.host && submit.port == suite.port) {
            "DC API submission URL must belong to the configured conformance suite"
        }
        val origin = "${suite.protocol.name}://${suite.host}" +
            if (suite.port == suite.protocol.defaultPort) "" else ":${suite.port}"
        val request = interaction.request.getValue("digital").jsonObject.getValue("requests").jsonArray.single().jsonObject
        val protocol = when (requestMethod) {
            "request_uri_signed" -> "openid4vp-v1-signed"
            "request_uri_unsigned" -> "openid4vp-v1-unsigned"
            "request_uri_multisigned" -> "openid4vp-v1-multisigned"
            else -> error("Unknown DC API request method")
        }
        check(request["protocol"] == JsonPrimitive(protocol)) { "DC API protocol does not match the offered module variant" }
        val present = checkNotNull(dcApiPresent) { "No SDK DC API driver configured" }
        var walletStatus = "PRESENTED"
        val response = try {
            val result = present(protocol, request.getValue("data").jsonObject, origin)
            if ((result.data["error"] as? JsonPrimitive)?.contentOrNull != null) walletStatus = "REJECTED"
            buildJsonObject { put("protocol", result.protocol); put("data", result.data) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unsupported: UnsupportedDcApiProtocolException) {
            throw unsupported
        } catch (failure: Exception) {
            walletStatus = "REJECTED"
            buildJsonObject {
                put("exception", buildJsonObject {
                    put("name", failure::class.simpleName ?: "WalletSdkRejection")
                    put("message", "Wallet SDK rejected the DC API request")
                })
            }
        }
        check("protocol" !in response || response["protocol"] == JsonPrimitive(protocol)) {
            "DC API response protocol does not match the request"
        }
        val posted = conformanceHttp.post(interaction.submitUrl) {
            contentType(ContentType.Application.Json)
            setBody(response.toString())
        }
        check(posted.status.value in 200..299) { "DC API response submission failed: ${posted.status}" }
        return walletStatus
    }

    /**
     * Print test results summary
     */
    private fun printSummary(results: List<TestPlanResult>) {
        println()
        println("Test Results:")
        println("-".repeat(80))
        println("  Total modules: ${results.size}")

        val accepted = results.count { it.skipReason == null && it.isAccepted() }
        val skipped = results.count { it.skipReason != null }
        println("  Accepted: $accepted")
        println("  Unaccepted: ${results.size - accepted - skipped}")
        if (skipped > 0) println("  Skipped: $skipped (not applicable to this variant)")
        println()

        results.forEachIndexed { i, result ->
            val icon = when {
                result.skipReason != null -> "[SKIP]"
                result.isAccepted() -> "[PASS]"
                else -> "[UNACCEPTED]"
            }
            println("  [$i] $icon ${result.conformanceTestId.consoleId()}")
            println("       Conformance: ${result.conformanceResult.consoleOutcome()}")
            println("       Wallet:      ${result.walletStatus.consoleOutcome()}")
        }

        println("=".repeat(80))
        println()
    }

    private fun Url.sameOriginAs(expected: Url) =
        protocol == expected.protocol && host == expected.host && port == expected.port && user == null && password == null

    private fun requireSuiteOrigin(url: String) {
        check(Url(url).sameOriginAs(Url("https://$conformanceHost:$conformancePort"))) {
            "Wallet callback must belong to the configured conformance suite"
        }
    }

    /**
     * Stand in for the browser on the suite's implicit-callback page.
     *
     * The page the suite serves at the redirect URI carries JavaScript that POSTs
     * `window.location.hash` to a generated submit URL; a URL fragment never reaches a server, so the
     * suite has no other way to learn it. Without that POST the module aborts with "The fragment has
     * not been submitted by the user's browser", which is what happens when the redirect is merely
     * fetched. Replicating the two calls avoids driving a real browser just to run three lines of JS.
     */
    internal suspend fun openWalletRedirect(redirectUrl: String) {
        requireSuiteOrigin(redirectUrl)
        println("   Opening wallet response redirect")
        val redirectResponse = conformanceHttp.get(redirectUrl)
        check(redirectResponse.status.value in 200..299) { "Wallet redirect failed" }
        val submitUrl = IMPLICIT_SUBMIT_PATTERN.find(redirectResponse.bodyAsText())?.groupValues?.get(1)
            // Thymeleaf escapes forward slashes when inlining the URL into JavaScript.
            ?.replace("\\/", "/")
        if (submitUrl == null) {
            println("   No implicit-submit URL on the redirect page - nothing to submit")
            return
        }
        // window.location.hash includes the '#', and is empty when the URL carries no fragment.
        val fragment = redirectUrl.substringAfter('#', "").let { if (it.isEmpty()) "" else "#$it" }
        requireSuiteOrigin(submitUrl)
        println("   Submitting redirect fragment")
        val response = conformanceHttp.post(submitUrl) { setBody(fragment) }
        check(response.status.value in 200..299) { "Wallet redirect fragment submission failed" }
    }

    private companion object {
        /** Matches the submit URL in the suite's implicitCallback page: xhr.open('POST', '<url>', true) */
        val IMPLICIT_SUBMIT_PATTERN = Regex("""xhr\.open\('POST',\s*["']([^"']+)["']""")
    }
}

private enum class WalletResponse { PRESENTED, REJECTED, NONE }

private fun List<TestLogEntry>.observedWalletResponse(testId: String): WalletResponse? {
    if (isEmpty() || any { it.testId != testId }) return null
    val responses = filter { it.result == "SUCCESS" }.mapNotNull { entry ->
        when (entry.src?.substringAfterLast('.')) {
            "ExtractAuthorizationEndpointResponseFromFormBody",
            "ExtractAuthorizationEndpointResponse" -> entry.vpToken to entry.error
            "DecryptResponse" -> (entry.claims as? JsonObject)?.let { it["vp_token"] to it["error"] }
            else -> null
        }
    }
    if (responses.isEmpty()) return WalletResponse.NONE
    val presented = responses.any { (token, _) ->
        when (token) {
            is JsonPrimitive -> token.isString && token.content.isNotBlank()
            is JsonObject -> token.isNotEmpty()
            else -> false
        }
    }
    val rejected = responses.any { (_, error) -> error is JsonPrimitive && error.isString && error.content.isNotBlank() }
    return when {
        presented && responses.none { (_, error) -> error != null && error != JsonNull } -> WalletResponse.PRESENTED
        rejected && responses.none { (token, _) -> token != null && token != JsonNull } -> WalletResponse.REJECTED
        else -> null
    }
}
