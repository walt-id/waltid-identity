package id.walt.openid4vp.conformance.testplans.plans.vp.verifier

import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.X509TrustPolicy
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.verifier2.data.Verification2Session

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

    // TestKeysAndCerts.IACA_ROOT_CERT_PEM served at /mdoc-iaca-root.pem by the 5.3.4 suite.
    // Its mDL and status list carry separate leaf certificates issued by this same IACA.
    private val suiteMdlTrust by lazy {
        val pem = checkNotNull(javaClass.getResource("/haip/mdoc-iaca-root-5.3.4.pem")).readText()
        X509TrustPolicy(trustRoots = listOf(pem))
    }

    fun fullPlan(variant: VerifierVariant): Verification2Session.DefinedVerificationPolicies =
        Verification2Session.DefinedVerificationPolicies(
            // Explicit VC policies replace the verifier's signature-only default, so retain it.
            vc_policies = VCPolicyList(buildList {
                add(CredentialSignaturePolicy())
                if (variant.isHaip && variant.isMdoc) add(suiteMdlTrust)
                add(StatusPolicy(IETFStatusPolicyAttribute(value = 0u)))
            }),
        )
}
