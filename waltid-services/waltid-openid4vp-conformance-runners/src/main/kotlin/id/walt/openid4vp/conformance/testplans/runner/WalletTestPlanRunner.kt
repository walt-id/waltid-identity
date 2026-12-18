package id.walt.openid4vp.conformance.testplans.runner

import id.walt.openid4vp.conformance.testplans.http.ConformanceEvidenceRequired
import id.walt.openid4vp.conformance.report.FullPlanEvidence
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
import id.walt.openid4vp.conformance.utils.JsonUtils.lenientJson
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
import kotlinx.serialization.json.booleanOrNull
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
) {

    /**
     * Execute the test plan and return results
     */
    suspend fun test(): List<TestPlanResult> {
        println()
        println("=".repeat(80))
        println("Test Plan: ${testPlan.description}")
        println("=".repeat(80))
        println("  Plan name: ${testPlan.planName}")
        println("  Variant: ${testPlan.variant}")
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
            println("Test plan created: $testPlanId")
            println("View plan: https://$conformanceHost:$conformancePort/plan-detail.html?plan=$testPlanId")

            // Get test modules from create response
            val modules = planResponse.modules
            println("Test modules: ${modules.size}")
            modules.forEach { println("   - ${it.testModule}") }
            println()

            // Fetched once per plan: the suite publishes some modules for variants its own applicability
            // rules exclude, and running those produces failures that say nothing about the wallet.
            val moduleMetadata = conformance.getAvailableTestModules()

            // Run each module
            modules.forEachIndexed { index, module ->
                println("[${index + 1}/${modules.size}] Running module: ${module.testModule}")

                val inapplicable = WalletModuleApplicability.inapplicableReason(
                    testModule = module.testModule,
                    moduleMetadata = moduleMetadata[module.testModule],
                    variantSelection = testPlan.axisValues + module.variant.mapValues { it.value.jsonPrimitive.content },
                )
                val result = if (inapplicable != null) {
                    println("   Skipped: not applicable to this variant - $inapplicable")
                    TestPlanResult(
                        testName = "${testPlan.producerId}/${module.testModule}",
                        conformanceTestId = "N/A",
                        skipReason = "Not applicable to this variant: $inapplicable",
                    )
                } else {
                    runModuleRetryingTransport(testPlanId, module)
                }
                val qualified = if (testPlan.axisValues["response_mode"] == "dc_api.jwt") result.copy(
                    testName = "${testPlan.producerId}/${module.testModule}/${module.variant.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value.jsonPrimitive.content}" }}",
                ) else result
                FullPlanEvidence.record(testPlanId, index, module, qualified, reportRoot = reportRoot)
                results.add(qualified)

                println("   Result: ${result.walletStatus}")
                if (result.errorMessage != null) {
                    println("   Error: ${result.errorMessage}")
                }
                println()
            }
        } catch (e: Throwable) {
            failure = e
            if (results.isEmpty()) {
                results += TestPlanResult(
                    testName = testPlan.producerId,
                    conformanceTestId = "N/A",
                    conformanceResult = "ERROR",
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

        println("DEBUG: Creating test plan...")
        println("DEBUG: Plan name: ${testPlan.planName}")
        println("DEBUG: Variant JSON: $variantJson")
        println("DEBUG: Configuration: ${testPlan.configuration}")

        val createTestPlanUrl = conformance.createTestPlanUrlWithConfig {
            append("planName", testPlan.planName)
            append("variant", variantJson)
        }

        println("DEBUG: URL: $createTestPlanUrl")

        // POST /api/plan takes the test configuration as the raw request body (TestPlanApi
        // .createTestPlan(@RequestBody JsonObject config)). Wrapping it in another object makes the
        // suite store an empty configuration and every module then fails on missing config fields.
        val response = conformance.createTestPlan(createTestPlanUrl, testPlan.configuration)

        println("Created test plan: ${response.id}")
        return response
    }

    /**
     * Run [module], and once more when the failure is a connection reset.
     *
     * The reset is raised by the call that opens the authorization request through the tunnel.
     * The suite test is still running at that point, so it is cancelled before the retry or the
     * next module. Creating another test under the same plan alias while this one is alive is
     * what replaces the outcome with "Stopping test due to alias conflict".
     */
    private suspend fun runModuleRetryingTransport(
        testPlanId: String,
        module: CreateTestPlanResponse.Module,
    ): TestPlanResult {
        var attempt = 0
        while (true) {
            attempt++
            try {
                val result = runModule(testPlanId, module)
                val reset = result.conformanceResult == "ERROR" &&
                    result.errorMessage?.contains("connection reset", ignoreCase = true) == true
                if (attempt == 1 && reset) {
                    println("   Retrying ${module.testModule} once after a connection reset")
                    continue
                }
                return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: SuiteReachedTerminalBeforeReady) {
                if (attempt == 1 && interruptedBeforeReadyByGateway(e)) {
                    println(
                        "   Retrying ${module.testModule} once: the suite interrupted it before " +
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
                    errorMessage = e.message,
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
    private suspend fun runModule(testPlanId: String, module: CreateTestPlanResponse.Module): TestPlanResult {
        val moduleId = module.testModule
        // Held outside the try so a failure still reports the suite's test id: recording the module
        // name instead produced report rows whose log link pointed at a test that does not exist,
        // making exactly the failures that need investigating the ones that could not be investigated.
        var testId: String? = null
        var observedWalletStatus: String? = null

        try {
            // Create test instance for this module (same API as verifier tests)
            val createTestUrl = conformance.buildCreateTestUrl(testPlanId, module.testModule, module.variant)
            println("   Creating test: $createTestUrl")

            val createTestResponse = conformance.createTest(createTestUrl)
            testId = createTestResponse.id
            println("   Test ID: $testId")
            println("   View: https://$conformanceHost:$conformancePort/log-detail.html?log=$testId")

            // Wait for test to be ready (WAITING state)
            conformance.waitForTestStatus(testId, shouldBeWaiting = true)

            // In a wallet test plan the suite is the verifier: it publishes the authorization
            // request as a redirect at the wallet's authorization_endpoint (our adapter). Opening
            // that URL is what hands the request to the wallet, so there is no exposed
            // authorization_endpoint to read here - that only exists for verifier plans.
            val testRunResult = conformance.getTestRun(testId)
            if (testPlan.axisValues["response_mode"] == "dc_api.jwt") {
                observedWalletStatus = deliverDcApiRequest(testRunResult)
            } else {
                val requestUrl = testRunResult.getBrowserUrls().firstOrNull()
                    ?: error("Conformance suite published no browser URL to hand to the wallet")
                println("   Authorization request for the wallet: $requestUrl")

                val walletResponse = conformanceHttp.get(requestUrl)
                println("   Wallet (via adapter) responded: ${walletResponse.status}")
                val body = walletResponse.bodyAsText()
                observedWalletStatus = observedHttpWalletStatus(walletResponse.status.value, body)
                conformance.markBrowserUrlVisited(testId, requestUrl)

                // OpenID4VP 1.0 8.2: a redirect_uri returned in the direct_post response must be opened
                // in the end-user's browser, not consumed as a back channel. The suite fails the module
                // if nobody visits it, so stand in for the browser here.
                body.walletRedirectTo()?.let { redirectTo ->
                    println("   Opening redirect_uri from the direct_post response: $redirectTo")
                    submitRedirectFragment(conformanceHttp.get(redirectTo), redirectTo)
                }
            }

            // Wait for the test to complete. The negative modules ask for a screenshot of the
            // wallet's error page (ExpectRedirectUriErrorPage + waitForPlaceholders), so they only
            // leave WAITING once that evidence is supplied - same gate as the verifier happy flows.
            conformance.waitForTestStatus(testId, shouldBeWaiting = false, fulfillImagePlaceholders = true)

            // Get final result from test info
            val testInfo = conformance.getTestRunInfo(testId)

            // Wallet2 reports a successful transmission for a delivered OAuth error too.
            // Read the actual response fields observed at the suite endpoint before classifying it.
            if (observedWalletStatus == "DELIVERED") {
                observedWalletStatus = try {
                    conformance.getTestLog(testId).observedWalletResponse() ?: observedWalletStatus
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    println("   Could not read wallet response evidence (${e::class.simpleName})")
                    observedWalletStatus
                }
            }

            return TestPlanResult(
                testName = "${testPlan.producerId}/$moduleId",
                conformanceTestId = testId,
                conformanceStatus = testInfo.status,
                conformanceResult = testInfo.result,
                walletStatus = observedWalletStatus,
                expectedWalletStatus = expectedWalletStatus(moduleId),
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
                    is ConformanceEvidenceRequired -> e.message
                    is UnsupportedDcApiProtocolException -> "Wallet SDK capability gap: ${e.message}; this module did not test its intended condition"
                    else -> null
                },
                errorMessage = if (ConformanceTransportRetry.isConnectionReset(e)) {
                    "Connection reset"
                } else {
                    e.message ?: "Unknown error"
                },
            )
        }
    }

    private fun expectedWalletStatus(moduleId: String): String =
        if (testPlan.expectRejection || moduleId.startsWith("oid4vp-1final-wallet-negative-test-")) "REJECTED"
        else "PRESENTED"

    /** Relay suite data to the real SDK; emulate only the browser/platform transport boundary. */
    internal suspend fun deliverDcApiRequest(run: TestRunResult): String {
        val interaction = run.getBrowserApiRequests().single()
        val submit = Url(interaction.submitUrl)
        val suite = Url("https://$conformanceHost:$conformancePort")
        require(submit.protocol == suite.protocol && submit.host == suite.host && submit.port == suite.port) {
            "DC API submission URL must belong to the configured conformance suite"
        }
        val origin = "${suite.protocol.name}://${suite.host}" +
            if (suite.port == suite.protocol.defaultPort) "" else ":${suite.port}"
        val request = interaction.request.getValue("digital").jsonObject.getValue("requests").jsonArray.single().jsonObject
        val present = checkNotNull(dcApiPresent) { "No SDK DC API driver configured" }
        var walletStatus = "PRESENTED"
        val response = try {
            val result = present(request.getValue("protocol").jsonPrimitive.content,
                request.getValue("data").jsonObject, origin)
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
            println("  [$i] $icon ${result.testName}")
            println("       Conformance: ${result.conformanceResult}")
            println("       Wallet:      ${result.walletStatus}")
            if (result.errorMessage != null) {
                println("       Error:       ${result.errorMessage}")
            }
        }

        println("=".repeat(80))
        println()
    }

    /**
     * `redirect_to` the wallet reported after posting the response, if any.
     *
     * Read defensively: a rejected request answers with an error body instead.
     */
    private fun String.walletRedirectTo(): String? = runCatching {
        val result = lenientJson.parseToJsonElement(this).jsonObject
        // `redirect_to` covers same-device flows; for direct_post the verifier hands the redirect back
        // in its acknowledgement body, which the wallet surfaces verbatim as `verifier_response`.
        result["redirect_to"]?.jsonPrimitive?.contentOrNull
            ?: result["verifier_response"]?.jsonObject?.get("redirect_uri")?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    /**
     * Stand in for the browser on the suite's implicit-callback page.
     *
     * The page the suite serves at the redirect URI carries JavaScript that POSTs
     * `window.location.hash` to a generated submit URL; a URL fragment never reaches a server, so the
     * suite has no other way to learn it. Without that POST the module aborts with "The fragment has
     * not been submitted by the user's browser", which is what happens when the redirect is merely
     * fetched. Replicating the two calls avoids driving a real browser just to run three lines of JS.
     */
    private suspend fun submitRedirectFragment(redirectResponse: HttpResponse, redirectUrl: String) {
        val submitUrl = IMPLICIT_SUBMIT_PATTERN.find(redirectResponse.bodyAsText())?.groupValues?.get(1)
            // Thymeleaf escapes forward slashes when inlining the URL into JavaScript.
            ?.replace("\\/", "/")
        if (submitUrl == null) {
            println("   No implicit-submit URL on the redirect page - nothing to submit")
            return
        }
        // window.location.hash includes the '#', and is empty when the URL carries no fragment.
        val fragment = redirectUrl.substringAfter('#', "").let { if (it.isEmpty()) "" else "#$it" }
        println("   Submitting redirect fragment (${fragment.length} chars) to $submitUrl")
        conformanceHttp.post(submitUrl) { setBody(fragment) }
    }

    private companion object {
        /** Matches the submit URL in the suite's implicitCallback page: xhr.open('POST', '<url>', true) */
        val IMPLICIT_SUBMIT_PATTERN = Regex("""xhr\.open\('POST',\s*["']([^"']+)["']""")
    }
}

private fun List<TestLogEntry>.observedWalletResponse(): String? {
    val responses = filter { it.result == "SUCCESS" }.mapNotNull { entry ->
        when (entry.src?.substringAfterLast('.')) {
            "ExtractAuthorizationEndpointResponseFromFormBody",
            "ExtractAuthorizationEndpointResponse" -> entry.vpToken to entry.error
            "DecryptResponse" -> (entry.claims as? JsonObject)?.let { it["vp_token"] to it["error"] }
            else -> null
        }
    }
    val presented = responses.any { (vpToken, _) -> vpToken != null && vpToken != JsonNull }
    val rejected = responses.any { (_, error) -> (error as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true }
    return when {
        presented && !rejected -> "PRESENTED"
        rejected && !presented -> "REJECTED"
        else -> null
    }
}

private fun observedHttpWalletStatus(status: Int, body: String): String? {
    if (status == 400 || status == 422) return "REJECTED"
    if (status !in 200..299) return null
    val transmitted = runCatching {
        (lenientJson.parseToJsonElement(body).jsonObject["transmission_success"] as? JsonPrimitive)?.booleanOrNull
    }.getOrNull()
    return when (transmitted) {
        true -> "DELIVERED"
        false -> "DELIVERY_FAILED"
        null -> null
    }
}
