package id.walt.openid4vp.conformance.testplans.plans.vp.verifier

import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.X509TrustPolicy
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session

internal enum class RevocationCheck(val module: String, private val requiredEvidence: String) {
    STATUS_LIST("oid4vp-1final-verifier-present-revoked-credential", "authenticated status value 1"),
    IDENTIFIER_LIST("oid4vp-1final-verifier-present-credential-on-identifier-list", "authenticated identifier-list membership");

    fun failureReason(
        session: Verification2Session,
        expectedSessionId: String,
        expectedQueryId: String?,
        decision: AuthenticatedStatusRejection? = null,
    ): String? {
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

        // A redacted violation alone can also mean failed retrieval, authorization or signature checks.
        if (decision == null || decision.sessionId != session.id || decision.presentationId.isBlank() ||
            decision.presentationId != session.presentationId || decision.queryId != violation.queryId ||
            decision.credentialIndex != violation.credentialIndex || decision.mechanism.name != name
        ) {
            return "Verifier rejected the credential under its status policy without evidence of $requiredEvidence"
        }
        return null
    }
}

/**
 * VP policy configuration for OpenID4VP verifier conformance runs.
 *
 * Full-plan mode adds credential status checks and inherits the verifier's presentation policies.
 */
object ConformanceVerifierPolicies {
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
