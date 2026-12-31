package id.walt.openid4vp.conformance.testplans.runner.req

import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus

/**
 * Expected outcome for verifier conformance tests.
 * 
 * Used to map conformance test module IDs to their expected verification results,
 * allowing automated validation of verifier behavior in positive and negative test cases.
 */
enum class ExpectedVerifierOutcome {
    /**
     * Verifier should accept the presentation (valid credential, valid proof)
     */
    ACCEPT,
    
    /**
     * Verifier should reject the presentation (invalid signature, expired, etc.)
     */
    REJECT,
    
    /**
     * Test may be skipped if the verifier doesn't support the feature,
     * otherwise should accept
     */
    ACCEPT_OR_SKIP,
    
    /**
     * Test may be skipped if the verifier doesn't support the feature,
     * otherwise should reject
     */
    REJECT_OR_SKIP;

    // Full plans require execution even for optional features. Expiration is never a rejection.
    internal val fullPlanStatus: VerificationSessionStatus
        get() = when (this) {
            ACCEPT, ACCEPT_OR_SKIP -> VerificationSessionStatus.SUCCESSFUL
            REJECT, REJECT_OR_SKIP -> VerificationSessionStatus.FAILED
        }
}
