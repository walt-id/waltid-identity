package id.walt.openid4vp.conformance.testplans.plans

import id.walt.openid4vp.conformance.testplans.runner.req.ExpectedModuleOutcome
import id.walt.verifier2.data.Verification2Session

/**
 * Test Plan Result
 *
 * Represents the outcome of a conformance test module execution.
 *
 * For verifier tests:
 * - conformanceResult: Result from conformance suite (wallet simulation)
 * - verifierStatus: Status from local verifier instance
 *
 * For wallet tests:
 * - conformanceResult: Result from conformance suite (verifier simulation)
 * - walletStatus: Status from local wallet instance
 */
data class TestPlanResult(
    val testName: String = "unknown",
    val conformanceTestId: String,
    val conformanceStatus: String? = null,
    val conformanceResult: String? = null,
    val verifierStatus: Verification2Session.VerificationSessionStatus? = null,
    val walletStatus: String? = null,
    val errorMessage: String? = null,
    /**
     * Why this module was not run at all, or `null` if it was.
     *
     * A skipped module is neither a pass nor a failure: it is recorded so that a module the suite
     * published but that cannot apply stays visible in the report instead of being silently dropped.
     */
    val skipReason: String? = null,
    /**
     * What this module was required to produce. When absent, the legacy rule applies
     * (suite result `PASSED` and, if observed, a successful verification session).
     */
    val expected: ExpectedModuleOutcome? = null,
    /** Harness prerequisite that prevented completion; never a fabricated suite verdict. */
    val blockerReason: String? = null,
    /** Required wallet action, separate from the observed [walletStatus] and suite verdict. */
    val expectedWalletStatus: String? = null,
    /** The rejection check that matched this verifier session, never its raw reason. */
    val confirmedVerifierRejection: String? = null,
) {
    val passed: Boolean
        get() = when {
            blockerReason != null || errorMessage != null -> false
            expectedWalletStatus != null ->
                skipReason == null && conformanceTestId.isNotBlank() && conformanceTestId != "N/A" &&
                    conformanceStatus == "FINISHED" && conformanceResult in ACCEPTED_SUITE_RESULTS &&
                    walletStatus == expectedWalletStatus
            expected != null ->
                expected.acceptsConformanceResult(conformanceResult) && expected.acceptsVerifierStatus(verifierStatus)
            // Legacy wallet results already map the product action to PASSED.
            walletStatus != null -> walletStatus == "PASSED" &&
                (conformanceResult == null || conformanceResult in ACCEPTED_SUITE_RESULTS)
            else -> conformanceResult == "PASSED" &&
                (verifierStatus == null || verifierStatus == Verification2Session.VerificationSessionStatus.SUCCESSFUL)
        }

    // Local errors and timeouts with no suite observation are runner diagnostics only.
    internal val suiteResult: String?
        get() = conformanceResult.takeUnless { expectedWalletStatus != null && conformanceStatus == null }

    // A missing instance or unavailable evidence must not hide the request that failed.
    internal val blockerMessage: String?
        get() = blockerReason?.let { reason ->
            if (errorMessage == null || errorMessage == reason) reason else "$reason ($errorMessage)"
        }

    val message: String?
        get() = blockerMessage ?: errorMessage ?: when {
            passed -> null
            expected == null && conformanceResult != "PASSED" -> "Conformance: $conformanceResult"
            expected != null && !expected.acceptsConformanceResult(conformanceResult) ->
                "Conformance: $conformanceResult (expected one of ${expected.acceptedConformanceResults})"

            expected != null && !expected.acceptsVerifierStatus(verifierStatus) ->
                "Verifier: $verifierStatus (expected ${expected.verifier})"

            verifierStatus != null && verifierStatus != Verification2Session.VerificationSessionStatus.SUCCESSFUL ->
                "Verifier: $verifierStatus"

            else -> null
        }

    private companion object {
        val ACCEPTED_SUITE_RESULTS = setOf("PASSED", "WARNING", "REVIEW")
    }
}
