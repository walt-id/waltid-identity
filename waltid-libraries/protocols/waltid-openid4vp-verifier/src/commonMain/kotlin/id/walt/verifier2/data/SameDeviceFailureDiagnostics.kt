package id.walt.verifier2.data

import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.policies.WebhookPolicy
import id.walt.policies2.vp.policies.VPPolicy2
import id.walt.verifier2.verification2.Verifier2PolicyResults

/** Only a policy endpoint's explicit JSON denial is intended for its relying party. */
private fun CredentialPolicyResult.webhookDenial(includeWebhookDenials: Boolean): CredentialPolicyResult? =
    if (includeWebhookDenials && !success && policy is WebhookPolicy && (result != null || resultTruncated))
        copy(policy = policy.publicView())
    else null

/** Diagnostic outcomes only: policy payloads and exception messages may contain presented claims. */
internal fun CredentialPolicyResult.diagnosticView(includeWebhookDenials: Boolean = false) = webhookDenial(includeWebhookDenials) ?: copy(
    policy = policy.publicView(),
    result = null,
    resultTruncated = false,
    error = if (success) null else "Policy '${policy.id}' failed.",
)

internal fun VPPolicy2.PolicyRunResult.diagnosticView() = copy(
    results = emptyMap(),
    errors = errors.map { VPPolicy2.PolicyRunError("presentation_invalid", "Policy '${policyExecuted.id}' failed.") },
)

internal fun Verifier2PolicyResults.diagnosticView(includeWebhookDenials: Boolean = false) = copy(
    vpPolicies = vpPolicies.mapValues { (_, results) -> results.mapValues { (_, result) -> result.diagnosticView() } },
    vcPolicies = vcPolicies.map { it.diagnosticView(includeWebhookDenials) },
    specificVcPolicies = specificVcPolicies.mapValues { (_, results) -> results.map { it.diagnosticView(includeWebhookDenials) } },
)

internal fun SessionFailure.diagnosticView(includeWebhookDenials: Boolean = false): SessionFailure = when (this) {
    is SessionFailure.VcPolicyViolations -> copy(
        reason = "Credential policy verification failed. Failed VC policies: " + violations.map { it.policy.id }.distinct().joinToString(", "),
        violations = violations.map { it.diagnosticView(includeWebhookDenials) },
    )
    is SessionFailure.PresentationValidation -> copy(
        reason = "Presentation validation failed." + failedPolicies.values.flatMap { it.keys }.distinct()
            .takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = " Failed VP policies: ").orEmpty(),
        failedPolicies = failedPolicies.mapValues { (_, results) -> results.mapValues { (_, result) -> result.diagnosticView() } },
    )
    is SessionFailure.DcqlFulfillment -> copy(reason = "Presentation does not satisfy the DCQL query.")
    is SessionFailure.WalletErrorResponse -> copy(
        reason = "Wallet returned an error response.",
        error = "wallet_error",
        errorDescription = null,
        state = null,
    )
}

/** Sanitize historical errors when loading a session. Successful policy evidence has its own retention rules. */
internal fun Map<String, Map<String, VPPolicy2.PolicyRunResult>>.publicPolicyResults() =
    mapValues { (_, policies) ->
        policies.mapValues { (_, result) ->
            if (result.success && result.errors.isEmpty()) result
            else result.copy(results = emptyMap(), errors = result.errors.map { it.publicView() })
        }
    }

internal fun CredentialPolicyResult.publicPolicyResult(includeWebhookDenials: Boolean = false) = webhookDenial(includeWebhookDenials) ?: copy(
    result = result.takeIf { success },
    resultTruncated = false,
    policy = policy.publicView(),
    error = when {
        success -> null
        policy.id == "expiration" && error == "Credential has expired" -> error
        policy.id == "not-before" && error == "Credential is not yet valid" -> error
        else -> "Credential did not pass the '${policy.id}' policy"
    },
)
