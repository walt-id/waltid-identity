package id.walt.openid4vp.conformance.testplans.runner

import com.nimbusds.jose.JWEObject
import id.walt.openid4vp.conformance.adapter.DcApiWalletOutcome
import id.walt.openid4vp.conformance.adapter.HttpWalletOutcome
import id.walt.openid4vp.conformance.adapter.HttpWalletOutcome.LocalRejection
import id.walt.openid4vp.conformance.adapter.VpWalletHttpObserver
import id.walt.openid4vp.conformance.adapter.WalletHolderInteraction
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
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestResponse
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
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
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import io.ktor.http.Url
import io.ktor.http.ContentType
import io.ktor.http.contentType
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import id.waltid.openid4vp.wallet.DcApiRequestObjectTypeException
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.UnsupportedDcApiProtocolException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode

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
    private val dcApiPresent: (suspend (String, JsonObject, String) -> DcApiWalletOutcome)? = null,
    private val conformance: ConformanceInterface = ConformanceInterface(conformanceHost, conformancePort),
    private val reportRoot: String = ConformanceReportWriter.DEFAULT_REPORT_ROOT,
    private val httpWallet: VpWalletHttpObserver = VpWalletHttpObserver(),
    private val holder: WalletHolderInteraction? = null,
) {

    /**
     * Execute the test plan and return results
     */
    suspend fun test(): List<TestPlanResult> = runModules(null)

    internal suspend fun runModules(simulatedHolderModules: Set<String>?): List<TestPlanResult> {
        if (simulatedHolderModules != null) {
            require(holder != null && testPlan.isHAIP && ConformanceExecutionMode.current == ConformanceExecutionMode.FULL_PLAN)
        }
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
                // Keep the original suite index for variant, attempt and terminal-log checks.
                if (simulatedHolderModules != null && module.testModule !in simulatedHolderModules) return@forEachIndexed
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
            simulatedHolder = simulatedHolderModules != null,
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
            val expected = expectedWalletStatus(module.testModule)
            val history = FullPlanAttempts(testPlanId, index, reportRoot, expected)
            return history.run(conformance, "${testPlan.producerId}/${module.testModule}") {
                runModule(testPlanId, module, it)
            }.copy(expectedWalletStatus = expected)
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
        var walletBlocker: String? = null
        var localRejection = false
        var dcApiResponse: DcApiCredentialResponse? = null

        suspend fun blocked(id: String, reason: String): TestPlanResult {
            val suite = cancelAndObserve(id, testPlanId, moduleId)
            return TestPlanResult(
                testName = "${testPlan.producerId}/$moduleId",
                conformanceTestId = id,
                conformanceStatus = suite?.status,
                conformanceResult = suite?.result,
                walletStatus = observedWalletStatus,
                expectedWalletStatus = expectedWalletStatus(moduleId),
                blockerReason = reason,
            )
        }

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
                check(createTestResponse.name == moduleId)
                attempts?.dispatch()
                val outcome = deliverDcApiRequest(
                    createTestResponse, testRunResult, module.variant.getValue("request_method").jsonPrimitive.content,
                )
                dcApiResponse = when (outcome) {
                    is DcApiWalletOutcome.Fulfilled -> outcome.response
                    DcApiWalletOutcome.LocalAbort, DcApiWalletOutcome.HolderInteractionRequired,
                    DcApiWalletOutcome.UnresolvedPreview -> {
                        if (outcome == DcApiWalletOutcome.LocalAbort) {
                            observedWalletStatus = "ABORTED"
                            attempts?.observedWallet(observedWalletStatus)
                            walletBlocker = "Wallet2 aborted locally. A real platform interaction and rejection evidence are required"
                        } else if (outcome == DcApiWalletOutcome.HolderInteractionRequired) {
                            walletBlocker = "Wallet2 DC API requires holder interaction before replying"
                        } else {
                            walletBlocker = "Wallet2 DC API preview returned no typed decision or platform response"
                        }
                        return blocked(testId, walletBlocker)
                    }
                }
                observedWalletStatus = "DELIVERED"
                attempts?.observedWallet(observedWalletStatus)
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
                val review = holder?.takeIf {
                    testPlan.isHAIP && testPlan.axisValues["response_mode"] == "direct_post.jwt" && it.handlesHttp(moduleId)
                }
                val outcome = if (review != null) {
                    check(createTestResponse.name == moduleId)
                    requireSuiteOrigin(createTestResponse.url)
                    val base = Url(createTestResponse.url)
                    check(base.encodedQuery.isEmpty() && base.fragment.isEmpty())
                    review.reviewHttp(createTestResponse, target.encodedQuery)
                        ?: return blocked(testId, "No holder-authorized Wallet2 refusal was sent")
                } else httpWallet.deliver(conformanceHttp, requestUrl)
                val transmission = (outcome as? HttpWalletOutcome.Transmission)?.result
                localRejection = outcome is LocalRejection
                observedWalletStatus = when {
                    localRejection -> "REJECTED"
                    transmission?.transmissionSuccess == true -> "DELIVERED"
                    transmission?.transmissionSuccess == false -> "DELIVERY_FAILED"
                    else -> null
                }
                if (observedWalletStatus == null) {
                    walletBlocker = "No matching Wallet2 presentation result or typed validation rejection"
                } else if (!testPlan.matchesHttpRejection(moduleId, outcome as? LocalRejection)) {
                    walletBlocker = "Wallet2 rejection did not match the request under test"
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
            if (dcApiResponse != null) attempts?.observedSuite(testInfo.status, testInfo.result)

            // Wallet2 reports a successful transmission for a delivered OAuth error too.
            // Read the actual response fields observed at the suite endpoint before classifying it.
            if (observedWalletStatus == "DELIVERED" || localRejection) {
                val response = try {
                    val expectedError = if (attempts != null && !localRejection) expectedEncryptedError(moduleId) else null
                    conformance.getTestLog(testId).observedWalletResponse(testId, dcApiResponse, expectedError)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    println("   Could not read wallet response evidence (${e::class.simpleName})")
                    null
                }
                when {
                    localRejection -> if (response != WalletResponse.NONE) {
                        walletBlocker = "Missing or conflicting suite evidence for a local Wallet2 rejection"
                    }
                    response == WalletResponse.PRESENTED || response == WalletResponse.REJECTED -> {
                        observedWalletStatus = response.name
                        attempts?.observedWallet(observedWalletStatus)
                    }
                    else -> walletBlocker = "No unambiguous presentation or error in this test's response log"
                }
            }

            return TestPlanResult(
                testName = "${testPlan.producerId}/$moduleId",
                conformanceTestId = testId,
                conformanceStatus = testInfo.status,
                conformanceResult = testInfo.result,
                walletStatus = observedWalletStatus,
                expectedWalletStatus = expectedWalletStatus(moduleId),
                blockerReason = walletBlocker,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SuiteReachedTerminalBeforeReady) {
            throw e
        } catch (e: Exception) {
            val id = testId
            val suite = id?.let { cancelAndObserve(it, testPlanId, moduleId) }
            return TestPlanResult(
                testName = "${testPlan.producerId}/$moduleId",
                conformanceTestId = id ?: "N/A",
                conformanceStatus = suite?.status ?: (e as? ConformanceEvidenceRequired)?.suiteStatus,
                conformanceResult = when {
                    suite != null -> suite.result
                    e is ConformanceEvidenceRequired -> e.suiteResult
                    e is UnsupportedDcApiProtocolException -> null
                    else -> "ERROR"
                },
                walletStatus = observedWalletStatus,
                expectedWalletStatus = expectedWalletStatus(moduleId),
                blockerReason = if (id == null) "Suite did not create a test instance" else when (e) {
                    is ConformanceEvidenceRequired -> listOfNotNull(e.message, walletBlocker).joinToString(". ")
                    is UnsupportedDcApiProtocolException -> "Wallet SDK does not support this DC API protocol"
                    else -> walletBlocker
                },
                errorMessage = e.safeConformanceFailure(if (id == null) "Create test" else "Run test"),
            )
        }
    }

    /** A local stop can race a real suite verdict. Keep that verdict separate from the driver outcome. */
    private suspend fun cancelAndObserve(testId: String, planId: String, moduleId: String): TestRunInfo? {
        try {
            conformance.cancelTest(testId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("   Could not cancel test before the next module (${e::class.simpleName})")
        }
        if (testPlan.axisValues["response_mode"] != "dc_api.jwt") return null
        return try {
            conformance.getTestRunInfo(testId).takeIf {
                it.id == testId && it.testId == testId && it.planId == planId && it.testName == moduleId
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("   Could not read DC API test status after cancellation (${e::class.simpleName})")
            null
        }
    }

    private fun expectedWalletStatus(moduleId: String): String =
        WalletModuleApplicability.expectedWalletStatus(moduleId, testPlan.expectRejection)

    // These HAIP fixtures provide usable encryption keys. Wallet2 encrypts its refusal or stops locally.
    private fun expectedEncryptedError(moduleId: String): OID4VPErrorCode? {
        if (!testPlan.isHAIP || testPlan.axisValues["response_mode"] != "direct_post.jwt") return null
        return when (moduleId) {
            "oid4vp-1final-wallet-negative-test-required-non-matching-credential",
            "oid4vp-1final-wallet-negative-test-claim-not-in-credential" -> OID4VPErrorCode.ACCESS_DENIED
            "oid4vp-1final-wallet-negative-test-missing-nonce",
            "oid4vp-1final-wallet-negative-test-redirect-uri-with-direct-post" -> OID4VPErrorCode.INVALID_REQUEST
            "oid4vp-1final-wallet-negative-test-unknown-transaction-data-type" -> OID4VPErrorCode.INVALID_TRANSACTION_DATA
            else -> null
        }
    }

    /** Relay suite data to the real SDK; emulate only the browser/platform transport boundary. */
    internal suspend fun deliverDcApiRequest(
        created: CreateTestResponse, run: TestRunResult, requestMethod: String,
    ): DcApiWalletOutcome {
        check(run.id == created.id && run.name == created.name) { "DC API interaction belongs to another test" }
        val interaction = run.getBrowserApiRequests().single()
        val submit = Url(interaction.submitUrl)
        val base = Url(created.url)
        val suite = Url("https://$conformanceHost:$conformancePort")
        // Stock 5.3.4 appends a random browser_api path to this test's URL (which may use a plan alias).
        require(listOf(base, submit).all { it.sameOriginAs(suite) && it.fragment.isEmpty() && it.encodedQuery.isEmpty() } &&
            submit.encodedPath.substringBeforeLast('/') == "${base.encodedPath}/browser_api" &&
            submit.encodedPath.substringAfterLast('/').matches(Regex("[a-zA-Z0-9]{20}"))) {
            "DC API submission URL must belong to the created suite test"
        }
        val origin = DcApiWallet.canonicalizePlatformOrigin(suite.toString())
        val request = interaction.request.getValue("digital").jsonObject.getValue("requests").jsonArray.single().jsonObject
        val protocol = when (requestMethod) {
            "request_uri_signed" -> "openid4vp-v1-signed"
            "request_uri_unsigned" -> "openid4vp-v1-unsigned"
            "request_uri_multisigned" -> "openid4vp-v1-multisigned"
            else -> error("Unknown DC API request method")
        }
        check(request["protocol"] == JsonPrimitive(protocol)) { "DC API protocol does not match the offered module variant" }
        val present = checkNotNull(dcApiPresent) { "No SDK DC API driver configured" }
        val data = request.getValue("data").jsonObject
        require(data.isNotEmpty()) { "Empty DC API request" }
        when (requestMethod) {
            "request_uri_signed" -> require((data["request"] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } == true)
            "request_uri_multisigned" -> require(data["request"] is JsonObject)
            "request_uri_unsigned" -> require("request" !in data)
        }
        val haipDcApi = testPlan.isHAIP && testPlan.axisValues["response_mode"] == "dc_api.jwt"
        var typeError: DcApiRequestObjectTypeException? = null
        val preview = try {
            present(protocol, data, origin)
        } catch (e: DcApiRequestObjectTypeException) {
            val defect = if (e.missing) "missing" else "invalid"
            if (!haipDcApi || data.keys != setOf("request") ||
                created.name != "oid4vp-1final-wallet-negative-test-$defect-request-object-typ" ||
                e.protocol.value != protocol || e.origin != origin
            ) return DcApiWalletOutcome.UnresolvedPreview
            typeError = e
            DcApiWalletOutcome.HolderInteractionRequired
        }
        val outcome = if (holder != null && haipDcApi && preview == DcApiWalletOutcome.HolderInteractionRequired) {
            val decision = if (typeError != null) {
                holder.reviewRequestType(created.id, typeError)
            } else {
                holder.reviewDcApi(created, preview, protocol, data, origin)
            }
            if (decision is DcApiWalletOutcome.Fulfilled && !stillWaitingFor(created, interaction)) {
                return DcApiWalletOutcome.UnresolvedPreview
            }
            decision
        } else preview
        val response = when (outcome) {
            DcApiWalletOutcome.LocalAbort, DcApiWalletOutcome.HolderInteractionRequired,
            DcApiWalletOutcome.UnresolvedPreview -> return outcome
            is DcApiWalletOutcome.Fulfilled -> outcome.response
        }
        check(response.protocol == protocol) { "DC API response protocol does not match the request" }
        // Only relay the SDK's error-only or encrypted response through the original platform interaction.
        when (response.data.keys.singleOrNull()) {
            "error" -> check(OID4VPErrorCode.entries.any { response.data["error"] == JsonPrimitive(it.code) })
            "response" -> {
                val encrypted = response.data.getValue("response").jsonPrimitive
                check(encrypted.isString)
                JWEObject.parse(encrypted.content)
            }
            else -> error("Invalid or conflicting DC API response")
        }
        val posted = conformanceHttp.post(interaction.submitUrl) {
            contentType(ContentType.Application.Json)
            setBody(DcApiWallet.encodeResponse(response))
        }
        check(posted.status.value in 200..299) { "DC API response submission failed: ${posted.status}" }
        return outcome
    }

    private suspend fun stillWaitingFor(
        created: CreateTestResponse, interaction: TestRunResult.BrowserApiRequest,
    ): Boolean {
        val current = conformance.getTestRun(created.id)
        if (current.id != created.id || current.name != created.name || current.error != null ||
            current.getBrowserApiRequests().singleOrNull() != interaction
        ) return false
        val info = conformance.getTestRunInfo(created.id)
        return info.id == created.id && info.testId == created.id && info.testName == created.name &&
            info.status == "WAITING"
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

private fun List<TestLogEntry>.observedWalletResponse(
    testId: String, dcApi: DcApiCredentialResponse?, expectedError: OID4VPErrorCode?,
): WalletResponse? {
    if (isEmpty() || any { it.testId != testId }) return null
    val successes = filter { it.result == "SUCCESS" }
    if (dcApi != null) {
        val received = successes.singleOrNull {
            it.src?.substringAfterLast('.') == "ExtractVP1FinalBrowserApiResponse"
        }?.apiResult
        if (received != Json.encodeToJsonElement(dcApi)) return null
        val decryptions = successes.filter { it.src?.substringAfterLast('.') == "DecryptResponse" }
        if ("error" in dcApi.data) return WalletResponse.REJECTED.takeIf { decryptions.isEmpty() }
        val decrypted = decryptions.singleOrNull() ?: return null
        if (decrypted.value != dcApi.data["response"]) return null
        val claims = decrypted.claims as? JsonObject ?: return null
        val token = claims["vp_token"] as? JsonObject ?: return null
        return WalletResponse.PRESENTED.takeIf { token.isNotEmpty() && "error" !in claims }
    }
    if (expectedError != null) {
        // The suite's negative HTTP modules validate the error but do not compare the returned state.
        val signed = successes.singleOrNull { it.src?.substringAfterLast('.') == "SignRequestObjectIncludeX5cHeader" }
        val state = (signed?.claims as? JsonObject)?.get("state") as? JsonPrimitive ?: return null
        if (!state.isString || state.content.isBlank()) return null
        val form = successes.singleOrNull {
            it.src?.substringAfterLast('.') == "ExtractAuthorizationEndpointResponseFromFormBody"
        } ?: return null
        val response = form.response as? JsonPrimitive ?: return null
        val decrypted = successes.singleOrNull { it.src?.substringAfterLast('.') == "DecryptResponse" } ?: return null
        val claims = decrypted.claims as? JsonObject ?: return null
        return WalletResponse.REJECTED.takeIf {
            response.isString && response.content.isNotBlank() && response == decrypted.value &&
                form.error == null && form.vpToken == null &&
                successes.none { it.src?.substringAfterLast('.') == "ExtractAuthorizationEndpointResponse" } &&
                claims["state"] == state && claims["error"] == JsonPrimitive(expectedError.code) && "vp_token" !in claims
        }
    }
    val responses = successes.mapNotNull { entry ->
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

// A transmitted response is verified separately using the suite's log. For HAIP authentication
// failures the wallet must stop locally, even if the suite accepts a response.
internal fun WalletTestPlan.matchesHttpRejection(moduleId: String, local: LocalRejection?): Boolean {
    if (local == null && !isHAIP) return true
    return when (moduleId) {
        "oid4vp-1final-wallet-negative-test-invalid-request-object-signature" -> local == LocalRejection.INVALID_SIGNATURE
        "oid4vp-1final-wallet-negative-test-invalid-request-object-typ" -> local == LocalRejection.INVALID_TYPE
        "oid4vp-1final-wallet-negative-test-missing-request-object-typ" -> local == LocalRejection.MISSING_TYPE
        "oid4vp-1final-wallet-negative-test-mismatched-client-id" -> local == LocalRejection.CLIENT_ID_MISMATCH
        "oid4vp-1final-wallet-negative-test-invalid-client-id-prefix" ->
            local == if (requiresSignedRequest) LocalRejection.UNSUPPORTED_PREFIX else LocalRejection.UNSIGNED_NOT_ALLOWED
        "oid4vp-1final-wallet-negative-test-missing-nonce" -> local == null || local == LocalRejection.MISSING_NONCE
        "oid4vp-1final-wallet-negative-test-unknown-transaction-data-type" -> local == null || local == LocalRejection.INVALID_TRANSACTION_DATA
        // The suite copies response_uri into redirect_uri. X.509 SAN DNS checks that host
        // during authentication, before Wallet2 checks for two destinations.
        "oid4vp-1final-wallet-negative-test-redirect-uri-with-direct-post" ->
            local == null || local == LocalRejection.CONFLICTING_DESTINATIONS ||
                (local == LocalRejection.REDIRECT_HOST_MISMATCH && !isHAIP && requiresSignedRequest &&
                    axisValues["client_id_prefix"] == "x509_san_dns")
        "oid4vp-1final-wallet-negative-test-response-uri-not-client-id" -> local == null || local == LocalRejection.DESTINATION_MISMATCH
        // A local failure cannot establish a disclosure decision or qualify an unknown module.
        else -> local == null
    }
}
