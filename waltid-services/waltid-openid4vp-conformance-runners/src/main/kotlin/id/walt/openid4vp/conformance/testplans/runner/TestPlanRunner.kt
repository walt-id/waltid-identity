package id.walt.openid4vp.conformance.testplans.runner

import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.report.FullPlanAttempts
import id.walt.openid4vp.conformance.testplans.consoleId
import id.walt.openid4vp.conformance.testplans.consoleOutcome
import id.walt.openid4vp.conformance.testplans.http.safeConformanceFailure
import id.walt.openid4vp.conformance.testplans.http.ConformanceEvidenceRequired
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.RevocationCheck
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierStatusEvidence
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.checkVerifierSession
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.http.SuiteReachedTerminalBeforeReady
import id.walt.openid4vp.conformance.testplans.http.Verifier2Interface
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.runner.req.ExpectedModuleOutcome
import id.walt.openid4vp.conformance.testplans.runner.req.TestPlanConfiguration
import id.walt.openid4vp.conformance.utils.JsonUtils.lenientJson
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CancellationException

class TestPlanRunner(
    val config: TestPlanConfiguration,
    http: HttpClient,
    val conformanceHost: String,
    val conformancePort: Int,
    val testPlanName: String = "unknown",
    val conformance: ConformanceInterface = ConformanceInterface(conformanceHost, conformancePort),
    private val conformanceHttp: HttpClient = HttpClient {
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
    },
    private val statusEvidence: VerifierStatusEvidence? = null,
) {
    companion object {
        val baseUrlBuilderSetup: URLBuilder.(host: String, port: Int) -> Unit = { cHost, cPort ->
            protocol = URLProtocol.HTTPS
            host = cHost
            port = cPort
        }
    }

    val verifier2 = Verifier2Interface(http)

    /**
     * Create the test plan and run every module it contains.
     *
     * A plan expands into many modules (suite 5.2.2 yields 4 for `iso_mdl`/`plain_vp` and 11 for
     * `sd_jwt_vc`/HAIP), most of them negative tests. Modules are run in sequence and each one
     * produces its own [TestPlanResult]; a failing module does not stop the others, so a single
     * run reports the whole matrix.
     */
    suspend fun test(): List<TestPlanResult> {
        println("Preparing verifier plan")

        // Create test plan
        val createTestPlanUrl = conformance.createTestPlanUrlWithConfig(
            config.testPlanCreationUrl
        )

        val createTestPlanResponse = conformance.createTestPlan(createTestPlanUrl, config.testPlanCreationConfiguration)

        val testPlanId = createTestPlanResponse.id
        val modules = createTestPlanResponse.modules
        println("Created test plan: ${testPlanId.consoleId()} with ${modules.size} module(s)")

        return modules.mapIndexed { index, module ->
            println()
            println("-- Module ${index + 1}/${modules.size}: ${module.testModule.consoleId()}")
            runCatching { runModuleRetryingTransport(testPlanId, index, module) }.getOrElse { error ->
                if (error is CancellationException) throw error
                val stopped = error as? SuiteReachedTerminalBeforeReady
                val diagnostic = error.safeConformanceFailure(
                    if (stopped == null) "Create test" else "Wait for test readiness"
                )
                println("Module ${module.testModule.consoleId()} failed: $diagnostic")
                TestPlanResult(
                    testName = "$testPlanName / ${module.testModule}",
                    conformanceTestId = stopped?.testId ?: "N/A",
                    conformanceStatus = stopped?.status,
                    conformanceResult = stopped?.result ?: "ERROR",
                    blockerReason = "Suite did not create a test instance".takeIf { stopped == null },
                    errorMessage = diagnostic,
                    expected = expectationFor(module.testModule),
                )
            }.let { conformance.recordResult(index, it) }
        }
    }

    internal suspend fun runModuleRetryingTransport(
        testPlanId: String,
        index: Int,
        module: CreateTestPlanResponse.Module,
        mode: ConformanceExecutionMode = ConformanceExecutionMode.current,
        reportRoot: String = ConformanceReportWriter.DEFAULT_REPORT_ROOT,
    ): TestPlanResult {
        if (mode == ConformanceExecutionMode.FULL_PLAN) {
            return FullPlanAttempts(testPlanId, index, reportRoot).run(conformance, "$testPlanName / ${module.testModule}") {
                runModule(testPlanId, module, it)
            }
        }

        // Ordinary CI retains its existing tunnel retry policy.
        var attempt = 0
        while (true) {
            attempt++
            try {
                val result = runModule(testPlanId, module)
                if (attempt == 1 && result.errorMessage?.contains("connection reset", ignoreCase = true) == true) {
                    println("Retrying ${module.testModule.consoleId()} once after a connection reset")
                    continue
                }
                if (attempt == 1 && unusedVerifierAfterGateway(result)) {
                    cancelQuietly(result.conformanceTestId)
                    println(
                        "Retrying ${module.testModule.consoleId()} once: the response endpoint returned a " +
                            "gateway status and the verifier session stayed unused",
                    )
                    continue
                }
                return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: SuiteReachedTerminalBeforeReady) {
                if (attempt == 1 && interruptedBeforeReadyByGateway(e)) {
                    println(
                        "Retrying ${module.testModule.consoleId()} once: the suite interrupted it before " +
                            "WAITING after a gateway status from the tunnel",
                    )
                    continue
                }
                throw e
            }
        }
    }

    private suspend fun interruptedBeforeReadyByGateway(error: SuiteReachedTerminalBeforeReady): Boolean {
        val log = try {
            conformance.getTestLog(error.testId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Could not read the suite log before a tunnel retry (${e::class.simpleName})")
            return false
        }
        return ConformanceTransportRetry.interruptedBeforeReadyByGateway(error, log)
    }

    private suspend fun unusedVerifierAfterGateway(result: TestPlanResult): Boolean {
        if (result.passed || result.verifierStatus != VerificationSessionStatus.UNUSED) return false
        val testId = result.conformanceTestId
        if (testId.isBlank() || testId == "N/A") return false
        val log = try {
            conformance.getTestLog(testId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Could not read the suite log before a tunnel retry (${e::class.simpleName})")
            return false
        }
        return ConformanceTransportRetry.unusedVerifierAfterGateway(
            verifierStatus = result.verifierStatus,
            passed = result.passed,
            log = log,
        )
    }

    private suspend fun cancelQuietly(testId: String) {
        if (testId.isBlank() || testId == "N/A") return
        try {
            conformance.cancelTest(testId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("Could not cancel test before retry (${e::class.simpleName})")
        }
    }

    /**
     * Expectation for [testModule], preferring what the test plan declares in
     * [TestPlanConfiguration.moduleOutcomes] and falling back to the suite's module naming
     * convention for modules the plan does not mention.
     */
    private fun expectationFor(testModule: String): ExpectedModuleOutcome {
        val declared = config.moduleOutcomes[testModule]
        if (declared == null) {
            println("NOTICE: module '${testModule.consoleId()}' is not declared in moduleOutcomes - inferring from its name")
        }
        return ExpectedModuleOutcome.forOutcome(
            declared ?: ExpectedModuleOutcome.undeclaredOutcomeFor(testModule)
        )
    }

    /** Run a single test module of the already created plan [testPlanId]. */
    private suspend fun runModule(
        testPlanId: String,
        module: CreateTestPlanResponse.Module,
        attempts: FullPlanAttempts? = null,
    ): TestPlanResult {
        val expected = expectationFor(module.testModule)
        println("Expecting suite result in ${expected.acceptedConformanceResults}, verifier to ${expected.verifier}")

        // Create test - pass the variant from the module definition
        val createTestUrl = conformance.buildCreateTestUrl(testPlanId, module.testModule, module.variant)
        val createTestResponse = conformance.createTest(createTestUrl)
        println()

        val testId = createTestResponse.id
        attempts?.created(testId)
        println("Created test: ${testId.consoleId()}")

        try {
            return completeCreatedModule(testId, module, expected, attempts)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (attempts != null && e is SuiteReachedTerminalBeforeReady) throw e
            // A module left running still holds the plan alias. The next createTest would replace
            // its outcome with an alias conflict. Cancel before that, including before a retry.
            cancelQuietly(testId)
            if (e is ConformanceEvidenceRequired) {
                return TestPlanResult(
                    testName = "$testPlanName / ${module.testModule}",
                    conformanceTestId = testId,
                    conformanceStatus = e.suiteStatus,
                    conformanceResult = e.suiteResult,
                    blockerReason = e.message,
                    expected = expected,
                )
            }
            if (attempts != null) throw e
            if (ConformanceTransportRetry.isConnectionReset(e)) {
                return TestPlanResult(
                    testName = "$testPlanName / ${module.testModule}",
                    conformanceTestId = testId,
                    conformanceResult = "ERROR",
                    errorMessage = "Connection reset",
                    expected = expected,
                )
            }
            if (e is SuiteReachedTerminalBeforeReady) throw e
            return TestPlanResult(
                testName = "$testPlanName / ${module.testModule}",
                conformanceTestId = testId,
                conformanceResult = "ERROR",
                errorMessage = e.safeConformanceFailure("Run test"),
                expected = expected,
            )
        } finally {
            // Also clear the observation on cancellation or a failed session read.
            statusEvidence?.finish(testId)
        }
    }

    private suspend fun completeCreatedModule(
        testId: String,
        module: CreateTestPlanResponse.Module,
        expected: ExpectedModuleOutcome,
        attempts: FullPlanAttempts?,
    ): TestPlanResult {
        println("Checking if test is already ready for presentation")
        conformance.waitForTestStatus(testId, shouldBeWaiting = true)

        // Initial test run result
        val testRunResult = conformance.getTestRun(testId)
        val authorizationEndpointToUse = testRunResult.getExposedAuthorizationEndpoint().replace("http://", "https://")

        println("-- Verifier 2 -- -> Creating verification session...")

        attempts?.dispatch()
        val verificationSessionResponse = verifier2.createVerificationSession(authorizationEndpointToUse, config.verificationSessionSetup)
        val verificationSessionId = verificationSessionResponse.sessionId
        println("Created verification session")

        println("-- Conformance & Verifier 2 -- -> Present to Verifier2")

        // Present
        val requestUrl = if (config.presentUsingFullRequestUrl) {
            verificationSessionResponse.fullAuthorizationRequestUrl
                ?: error("Verifier2 returned no full authorization request URL, required for url_query")
        } else {
            verificationSessionResponse.bootstrapAuthorizationRequestUrl
                ?: error("Verifier2 returned no bootstrap authorization request URL")
        }
        if (attempts != null && RevocationCheck.entries.any { it.module == module.testModule }) {
            statusEvidence?.begin(testId, verificationSessionId)
        }
        conformanceHttp.get(requestUrl)

        // Positive modules can wait for a result screenshot. Full-plan mode never fills it automatically.
        println("Waiting until Conformance processing is done...")
        val evidenceRequired = try {
            conformance.waitForTestStatus(testId, shouldBeWaiting = false, fulfillImagePlaceholders = true)
            null
        } catch (e: ConformanceEvidenceRequired) {
            e
        }

        val terminal = if (attempts != null && evidenceRequired == null) conformance.getTestRunInfo(testId) else null
        if (terminal != null) attempts?.observedSuite(terminal.status, terminal.result)
        val verifier2Info = try {
            verifier2.getVerificationSessionInfo(verificationSessionId, retryRead = attempts != null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (attempts == null) throw e
            if (evidenceRequired != null) cancelQuietly(testId)
            return TestPlanResult(
                testName = "$testPlanName / ${module.testModule}",
                conformanceTestId = testId,
                conformanceStatus = terminal?.status ?: evidenceRequired?.suiteStatus,
                conformanceResult = terminal?.result ?: evidenceRequired?.suiteResult,
                errorMessage = e.safeConformanceFailure("Read verifier session"),
                blockerReason = evidenceRequired?.message,
                expected = expected,
            )
        }
        println("Verifier2: status=${verifier2Info.status}")

        val verifierCheck = if (attempts != null) {
            checkVerifierSession(
                module.testModule,
                verifier2Info,
                verificationSessionId,
                config.verificationSessionSetup.core.dcqlQuery?.credentials?.singleOrNull(),
                expected.verifier,
                statusEvidence?.finish(testId),
            )
        } else null

        if (evidenceRequired != null) {
            val query = config.verificationSessionSetup.core.dcqlQuery?.credentials?.singleOrNull()
            val prompt = evidenceRequired.prompt
            val review = if (attempts != null && prompt != null && verifierCheck != null && verifierCheck.error == null &&
                expected.verifier.fullPlanStatus == VerificationSessionStatus.SUCCESSFUL &&
                verifier2Info.status == VerificationSessionStatus.SUCCESSFUL && verifier2Info.policyResults?.overallSuccess == true &&
                query != null && verifier2Info.authorizationRequest.dcqlQuery?.credentials?.singleOrNull() == query
            ) {
                VerifierScreenReview.local(conformanceHost, conformancePort)?.await(
                    conformance, module.testModule, prompt, testId, verificationSessionId,
                    verifier2Info.presentationId.orEmpty(), query.id,
                ) {
                    val current = verifier2.getVerificationSessionInfo(verificationSessionId, retryRead = true)
                    current.id == verificationSessionId && current.presentationId == verifier2Info.presentationId &&
                        current.status == VerificationSessionStatus.SUCCESSFUL && current.policyResults?.overallSuccess == true &&
                        current.authorizationRequest.dcqlQuery?.credentials?.singleOrNull() == query
                }
            } else null
            // Keep the actual terminal status even when a different image or presentation prevents qualification.
            if (review == null) cancelQuietly(testId)
            else attempts?.observedSuite(review.info.status, review.info.result)
            return TestPlanResult(
                testName = "$testPlanName / ${module.testModule}",
                conformanceTestId = testId,
                conformanceStatus = review?.info?.status ?: evidenceRequired.suiteStatus,
                conformanceResult = if (review == null) evidenceRequired.suiteResult else review.info.result,
                verifierStatus = verifier2Info.status,
                confirmedVerifierRejection = verifierCheck?.confirmedRejection,
                errorMessage = verifierCheck?.error,
                blockerReason = evidenceRequired.message.takeUnless { review?.matched == true },
                expected = expected,
            )
        }

        val testRunInfo = terminal ?: conformance.getTestRunInfo(testId)
        println("Conformance: status=${testRunInfo.status.consoleOutcome()} result=${testRunInfo.result.consoleOutcome()}")

        return TestPlanResult(
            testName = "$testPlanName / ${module.testModule}",
            conformanceTestId = testId,
            conformanceStatus = testRunInfo.status,
            conformanceResult = testRunInfo.result,
            verifierStatus = verifier2Info.status,
            expected = expected,
            confirmedVerifierRejection = verifierCheck?.confirmedRejection,
            errorMessage = verifierCheck?.error,
        )
    }


}
