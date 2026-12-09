package id.walt.openid4vp.conformance.testplans.plans.vp.verifier

import id.walt.policies2.vp.policies.VPPolicyList
import id.walt.policies2.vp.policies.VPVerificationPolicyManager
import id.walt.verifier2.data.Verification2Session

/**
 * VP policy configuration for OpenID4VP verifier conformance runs.
 *
 * Omits only the strict certificate profile because the OIDF suite signs test mdocs with a
 * CA-flagged leaf certificate that fails ISO 18013-5 document-signer profile checks.
 * Issuer COSE authentication, baseline chain checks, device-auth and other policies remain enabled.
 */
object ConformanceVerifierPolicies {
    private const val MSO_MDOC_CERTIFICATE_PROFILE = "mso_mdoc/certificate_profile"

    fun withoutMdocCertificateProfile(): Verification2Session.DefinedVerificationPolicies =
        Verification2Session.DefinedVerificationPolicies(
            vp_policies = VPPolicyList(
                jwtVcJson = VPVerificationPolicyManager.defaultJwtVcJsonPolicies,
                dcSdJwt = VPVerificationPolicyManager.defaultDcSdJwtPolicies,
                msoMdoc = VPVerificationPolicyManager.defaultMsoMdocPolicies.filterNot {
                    it.id == MSO_MDOC_CERTIFICATE_PROFILE
                },
            ),
        )
}
