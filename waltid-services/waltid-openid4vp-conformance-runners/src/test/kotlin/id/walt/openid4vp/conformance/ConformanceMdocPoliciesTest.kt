package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierVariantMatrix
import kotlin.test.Test
import kotlin.test.assertNull

class ConformanceMdocPoliciesTest {
    @Test
    fun `mdoc verifier plans inherit the service policies`() {
        for (variant in VerifierVariantMatrix.all().filter { it.isMdoc }) {
            val plan = Oid4vpVerifierVariantPlan(variant, "https://verifier.example", "suite.example", 443)
            assertNull(plan.config.verificationSessionSetup.core.policies.vp_policies, variant.id)
        }
    }
}
