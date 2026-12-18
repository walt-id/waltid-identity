package id.walt.openid4vp.conformance.testplans.plans.vp.verifier

import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.X509TrustPolicy
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session

/**
 * VP policy configuration for OpenID4VP verifier conformance runs.
 *
 * Full-plan mode adds credential status checks and inherits the verifier's presentation policies.
 */
object ConformanceVerifierPolicies {
    internal fun revocationFailureReason(
        session: Verification2Session,
        expectedSessionId: String,
        expectedQueryId: String?,
    ): String {
        if (session.id != expectedSessionId || session.status != Verification2Session.VerificationSessionStatus.FAILED) {
            return "Verifier did not report a rejection for this session"
        }
        // Both HAIP queries request a single credential. A different failure cannot establish revocation.
        val violation = (session.failure as? SessionFailure.VcPolicyViolations)?.violations?.singleOrNull()
        if (expectedQueryId == null || violation == null || violation.success || violation.policy !is StatusPolicy ||
            violation.queryId != expectedQueryId || violation.credentialIndex != 0
        ) {
            return "Verifier did not isolate a status policy rejection for the requested credential"
        }

        // Verifier2 redacts the cause before storing the session. Even StatusVerificationError covers
        // invalid signatures and claims. Only a typed decision from this evaluation could clear the gate.
        return "Verifier rejected the credential under its status policy without evidence of authenticated status value 1"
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
