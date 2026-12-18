package id.walt.openid4vp.conformance.testplans.plans.vp.verifier

import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.verifier2.data.Verification2Session
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute

/**
 * VP policy configuration for OpenID4VP verifier conformance runs.
 *
 * Full-plan mode adds credential status checks and inherits the verifier's presentation policies.
 */
object ConformanceVerifierPolicies {
    /** A signer/parsing failure is not proof that a revoked status value was evaluated. */
    internal fun revocationFailureReason(results: List<CredentialPolicyResult>): String? {
        val evaluatedRevocation = results.any {
            it.policy.id == "credential-status" && !it.success &&
                it.error?.contains("Status validation failed: expected one of [0], but got 1") == true
        }
        return if (evaluatedRevocation) null else
            "Revocation was not demonstrated: rejection did not evaluate revoked status value 1"
    }

    fun unsupportedModuleReason(module: String): String? =
        if (module == "oid4vp-1final-verifier-present-credential-on-identifier-list") {
            "ISO identifier-list validation is not implemented by the configured status policy; " +
                "a generic unsupported-status rejection cannot establish identifier-list checking"
        } else null

    fun fullPlan(): Verification2Session.DefinedVerificationPolicies =
        Verification2Session.DefinedVerificationPolicies(
            // Explicit VC policies replace the verifier's signature-only default, so retain it.
            vc_policies = VCPolicyList(listOf(
                CredentialSignaturePolicy(),
                StatusPolicy(IETFStatusPolicyAttribute(value = 0u)),
            )),
        )
}
