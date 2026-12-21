package id.walt.policies2.vc.policies

/**
 * Keys for services that can be injected into credential policy execution.
 *
 * Enterprise (or other) integrations register service callbacks under these keys via
 * [PolicyExecutionContext] and pass the context down through the verifier pipeline to
 * [CredentialVerificationPolicy2.verify]. Policies that need an injected service look
 * it up by key; policies that do not simply ignore the context.
 */
enum class PolicyServiceKey {
    /** Operation-local type metadata resolution shared with DCQL matching. */
    TYPE_METADATA_RESOLVER,

    /** Key for a [TrustRegistryServiceResolver] used by [ETSITrustListPolicy]. */
    TRUST_REGISTRY_RESOLVER,

    /** Key for a status-list signer authorizer used by [StatusPolicy] and [RevocationPolicy]. */
    STATUS_LIST_SIGNER_AUTHORIZER,

    /** Verifier-owned session ID for correlating credential policy requests. */
    VERIFICATION_SESSION_ID,

    /** Verifier-owned identifier of the current submission within the session. */
    VERIFICATION_PRESENTATION_ID,

    /** Optional host observer for authenticated revocations. */
    STATUS_DECISION_OBSERVER,
}

/**
 * Per-request context passed to [CredentialVerificationPolicy2.verify].
 *
 * Allows callers of the verification pipeline (e.g. an enterprise verifier) to inject
 * service callbacks that individual policies may consume without requiring global
 * mutable state, coroutine context elements, or other side channels.
 *
 * Policies that do not need any injected service can ignore this parameter.
 */
data class PolicyExecutionContext(
    val services: Map<PolicyServiceKey, Any> = emptyMap()
) {
    /**
     * Returns the service registered under [key] cast to [T], or `null` if no service
     * is registered or the registered value is not of the expected type.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getService(key: PolicyServiceKey): T? = services[key] as? T?

    fun withVerificationSessionId(id: String) = withVerificationAttempt(id, null)

    fun withVerificationAttempt(sessionId: String, presentationId: String?): PolicyExecutionContext {
        val session = services + (PolicyServiceKey.VERIFICATION_SESSION_ID to sessionId)
        return copy(services = if (presentationId == null) session - PolicyServiceKey.VERIFICATION_PRESENTATION_ID
            else session + (PolicyServiceKey.VERIFICATION_PRESENTATION_ID to presentationId))
    }

    fun withStatusDecisionObserver(observer: StatusDecisionObserver) =
        copy(services = services + (PolicyServiceKey.STATUS_DECISION_OBSERVER to observer))

    companion object {
        /** An empty context with no registered services. */
        val Empty = PolicyExecutionContext()
    }
}
