package id.walt.openid4vp.conformance.testplans.plans.vci.wallet

/** Preserve the shared CI profile while full-plan and explicit driver checks exercise FAPI. */
object VciWalletModuleApplicability {
    internal fun requireValidSelection(
        fullPlan: Boolean,
        requiredModules: Set<String>,
        requiredVariant: Map<String, String>,
        excludedModules: Set<String>,
    ) {
        require(!fullPlan || (requiredModules.isEmpty() && requiredVariant.isEmpty() && excludedModules.isEmpty())) {
            "Full-plan mode forbids wallet module/variant slices"
        }
    }

    fun skipReason(
        module: String,
        fullPlan: Boolean,
        explicitlySelected: Boolean = false,
        deferred: Boolean = false,
    ): String? = when {
        fullPlan || explicitlySelected -> null
        module.startsWith("fapi2-security-profile-final-client-test-") ->
            "FAPI client modules are outside the default CI profile; run full-plan mode or the explicit SDK driver check"
        deferred -> "Deferred issuance is outside the default CI profile; run full-plan mode or explicitly select it"
        else -> null
    }

    fun expectedWalletStatus(module: String): String = when (module) {
        "fapi2-security-profile-final-client-test-discovery-issuer-mismatch" -> "ISSUER_METADATA"
        "fapi2-security-profile-final-client-test-invalid-authorization-response-iss",
        "fapi2-security-profile-final-client-test-remove-authorization-response-iss",
        "fapi2-security-profile-final-client-test-ensure-authorization-response-with-invalid-state-fails",
        "fapi2-security-profile-final-client-test-ensure-authorization-response-with-invalid-missing-state-fails" -> "INVALID_CALLBACK"
        else -> "STORED"
    }

    /** Suite acceptance alone does not establish successful storage or the expected SDK rejection. */
    fun walletOutcomeFailure(module: String, observed: String): String? {
        val expected = expectedWalletStatus(module)
        return if (observed == expected) null else "Expected wallet outcome $expected, observed $observed"
    }
}
