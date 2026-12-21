package id.walt.policies2.vc.policies

/**
 * Receives each [StatusPolicy] revocation rejection after the verifier has stored the failed attempt.
 * Duplicate policies may report the same credential. The event is never part of policy results.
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
