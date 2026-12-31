package id.walt.openid4vp.conformance.testplans.plans.vp.verifier

import id.walt.policies2.vc.policies.AuthenticatedStatusRejection
import id.walt.policies2.vc.policies.StatusDecisionObserver

/** One in-process verifier per run. Its full-plan modules execute sequentially. */
class VerifierStatusEvidence internal constructor() {
    private class Attempt(val testId: String, val sessionId: String) {
        var rejection: AuthenticatedStatusRejection? = null
        var ambiguous = false
    }

    private var active: Attempt? = null

    @Synchronized
    internal fun begin(testId: String, sessionId: String) {
        check(active == null) { "Previous verifier status check still active" }
        active = Attempt(testId, sessionId)
    }

    @Synchronized
    internal fun observer(): StatusDecisionObserver? {
        val attempt = active ?: return null
        return StatusDecisionObserver { decision ->
            synchronized(this) {
                if (active === attempt && attempt.sessionId == decision.sessionId) {
                    if (attempt.rejection != null) attempt.ambiguous = true
                    attempt.rejection = decision
                }
            }
        }
    }

    /** Discard late callbacks and fail closed on multiple observations for the same attempt. */
    @Synchronized
    internal fun finish(testId: String): AuthenticatedStatusRejection? {
        val attempt = active?.takeIf { it.testId == testId } ?: return null
        active = null
        return attempt.rejection.takeUnless { attempt.ambiguous }
    }
}
