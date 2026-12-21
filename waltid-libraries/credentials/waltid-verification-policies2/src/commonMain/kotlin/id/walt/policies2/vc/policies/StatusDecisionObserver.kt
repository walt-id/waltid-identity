package id.walt.policies2.vc.policies

/**
 * Operation-local observer for authenticated revocations rejected by [StatusPolicy].
 * Different credentials may be evaluated concurrently. The event is never part of policy results.
 */
fun interface StatusDecisionObserver {
    fun onRejected(decision: AuthenticatedStatusRejection)
}

data class AuthenticatedStatusRejection(
    val sessionId: String,
    val presentationId: String,
    val queryId: String,
    val credentialIndex: Int,
    val mechanism: Mechanism,
) {
    enum class Mechanism { STATUS_LIST, IDENTIFIER_LIST }
}
