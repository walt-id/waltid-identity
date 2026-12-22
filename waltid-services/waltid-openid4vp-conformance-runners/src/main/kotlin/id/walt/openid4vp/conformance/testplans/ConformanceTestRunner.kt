@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.openid4vp.conformance.testplans

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.commons.config.ConfigManager
import id.walt.commons.testing.E2ETest
import id.walt.did.dids.DidService
import id.walt.did.dids.resolver.LocalResolver
import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.testplans.http.failedPlan
import id.walt.openid4vp.conformance.testplans.http.safeConformanceFailure
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierStatusEvidence
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierVariantMatrix
import id.walt.openid4vp.conformance.testplans.runner.TestPlanRunner
import id.walt.verifier2.OSSVerifier2FeatureCatalog
import id.walt.verifier2.OSSVerifier2ServiceConfig
import id.walt.verifier2.verifierModule
import id.walt.verifier2.verifierModuleWithStatusObserver
import kotlinx.serialization.ExperimentalSerializationApi
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class ConformanceTestRunner(
    verifier2UrlPrefix: String = "https://verifier2.localhost/verification-session",
    val conformanceHost: String = "localhost.emobix.co.uk",
    val conformancePort: Int = 8443,
    /**
     * Budget for the whole matrix. [E2ETest.testBlock] wraps the block in its own `runTest`, whose
     * default is 5 minutes - not enough now that one run executes every module of every variant.
     *
     * Raised from 45 minutes when the `redirect_uri` client-id prefix took the matrix from 10
     * variants to 14; negative modules additionally sit through a 30-second suite-side wait each.
     */
    val timeout: Duration = 90.minutes,
) {


    /** Every point of the OpenID4VP 1.0 verifier matrix. */
    private val testPlans: List<Oid4vpVerifierVariantPlan> =
        VerifierVariantMatrix.all().filter {
            ConformanceExecutionMode.current == ConformanceExecutionMode.CI || it.isHaip
        }.map {
            Oid4vpVerifierVariantPlan(it, verifier2UrlPrefix, conformanceHost, conformancePort)
        }


    fun run() {
        val localVerifierHost = "127.0.0.1"
        val localVerifierPort = 7003
        val statusEvidence = if (ConformanceExecutionMode.current == ConformanceExecutionMode.FULL_PLAN) VerifierStatusEvidence() else null

        E2ETest(localVerifierHost, localVerifierPort, failEarly = true, loglevelOption = "error").testBlock(
            timeout = timeout,
            features = listOf(OSSVerifier2FeatureCatalog),
            preload = {
                ConfigManager.preloadConfig(
                    "verifier-service", OSSVerifier2ServiceConfig(
                        clientId = "NOT-CONFIGURED_verifier2",
                        urlPrefix = "NOT-CONFIGURED_http://$localVerifierHost:$localVerifierPort/verification-session",
                        urlHost = "NOT-CONFIGURED_openid4vp://authorize"
                    )
                )
            },
            init = {
                DidService.apply {
                    registerResolver(LocalResolver())
                    updateResolversForMethods()
                }
            },
            module = {
                if (statusEvidence == null) verifierModule()
                else verifierModuleWithStatusObserver(observerFactory = statusEvidence::observer)
            },
        ) {
            val http = conformanceHttpClient()

            val conformance = ConformanceInterface(conformanceHost, conformancePort)

            conformanceStep("Check if conformance available") {
                val conformanceVersion = conformance.getServerVersion()
                assertNotNull(conformanceVersion)
                println("✅ Conformance server available!")
            }

            val results = mutableListOf<TestPlanResult>()
            testPlans.forEach { plan ->
                val planName = plan.name
                println("\nRunning verifier plan: $planName")
                val planResults = runCatching {
                    TestPlanRunner(
                        plan.config, http, conformanceHost, conformancePort, planName, statusEvidence = statusEvidence,
                    ).test()
                }.getOrElse { error ->
                    println("Plan $planName failed: ${error.safeConformanceFailure()}")
                    listOf(error.failedPlan(planName))
                }
                println("Plan $planName completed: ${planResults.count { it.passed }}/${planResults.size} module(s) passed")
                planResults.forEach {
                    println("  ${if (it.passed) "✅" else "❌"} ${it.conformanceTestId.consoleId()}: conformance=${it.conformanceResult.consoleOutcome()}, verifier=${it.verifierStatus}")
                }
                results += planResults
            }

            ConformanceReportWriter.writeTestPlanResults(
                role = ConformanceReportWriter.Role.VP_VERIFIER,
                results = results,
                conformanceHost = conformanceHost,
                conformancePort = conformancePort,
                producer = PRODUCER,
            )
            ConformanceReportWriter.failIfNeededFromTestPlanResults(
                role = ConformanceReportWriter.Role.VP_VERIFIER,
                results = results,
            )
        }
    }

    companion object {
        /** Owns every entry of the OpenID4VP verifier matrix in the role report. */
        private const val PRODUCER = "vp-verifier-matrix"
    }
}


fun main() = ConformanceTestRunner().run()
