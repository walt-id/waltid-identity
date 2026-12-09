package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.ConformanceVerifierPolicies
import id.walt.policies2.vp.policies.CertificateProfileMdocVpPolicy
import id.walt.policies2.vp.policies.VPVerificationPolicyManager
import kotlin.test.Test
import kotlin.test.assertEquals

class ConformanceMdocPoliciesTest {
    @Test
    fun `suite exception removes only the certificate profile`() {
        val configured = requireNotNull(ConformanceVerifierPolicies.withoutMdocCertificateProfile().vp_policies)
        assertEquals(
            VPVerificationPolicyManager.defaultMsoMdocPolicies.filterNot { it is CertificateProfileMdocVpPolicy }.map { it.id },
            configured.msoMdoc.map { it.id },
        )
        assertEquals(VPVerificationPolicyManager.defaultJwtVcJsonPolicies, configured.jwtVcJson)
        assertEquals(VPVerificationPolicyManager.defaultDcSdJwtPolicies, configured.dcSdJwt)
    }
}
