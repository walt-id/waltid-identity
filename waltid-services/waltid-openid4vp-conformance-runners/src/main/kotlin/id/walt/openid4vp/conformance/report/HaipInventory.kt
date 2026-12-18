package id.walt.openid4vp.conformance.report

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Role
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse
import id.walt.openid4vp.conformance.testplans.plans.vci.wallet.VciWalletModuleApplicability
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.RevocationCheck
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierRejection
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierVariantMatrix
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletModuleApplicability
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Stock suite 5.3.4 inventory, derived from the published HAIP plans and module applicability.
 * The CSV contains distinguishing axes. The fixed axes below come from VCIWalletTestPlanHaip,
 * VP1FinalWalletTestPlanHaip and VP1FinalVerifierTestPlanHaip, independently of runner selection.
 */
internal object HaipInventory {
    private const val VCI_WALLET = "oid4vci-1_0-wallet-haip-test-plan"
    private const val VP_WALLET = "oid4vp-1final-wallet-haip-test-plan"
    private const val VP_VERIFIER = "oid4vp-1final-verifier-haip-test-plan"

    data class Profile(val name: String, val selectors: JsonObject) {
        val role: Role = when (name) {
            VCI_WALLET -> Role.VCI_WALLET
            VP_WALLET -> Role.VP_WALLET
            VP_VERIFIER -> Role.VP_VERIFIER
            else -> error("Unexpected full-plan name")
        }

        // TestPlanApi resolves unset plan defaults before TestRunner combines plan and module axes.
        fun effective(module: CreateTestPlanResponse.Module): JsonObject = buildJsonObject {
            if (role == Role.VP_WALLET) put("credential_type", "custom")
            if (role == Role.VCI_WALLET) put("grant_management", "disabled")
            selectors.forEach { (key, value) -> put(key, value) }
            module.variant.forEach { (key, value) -> put(key, value) }
        }

        private val verifierOutcomes by lazy {
            val variant = VerifierVariantMatrix.haip().single { it.testPlanCreationVariant() == selectors }
            Oid4vpVerifierVariantPlan.moduleOutcomes(variant, ConformanceExecutionMode.FULL_PLAN)
        }

        /** Use the declared plan policy independently of the observed product and suite verdicts. */
        fun requiredOutcome(module: String): RequiredOutcome = when (role) {
            Role.VCI_WALLET -> RequiredOutcome(walletStatus = VciWalletModuleApplicability.expectedWalletStatus(module))
            Role.VP_WALLET -> RequiredOutcome(walletStatus = WalletModuleApplicability.expectedWalletStatus(module))
            Role.VP_VERIFIER -> {
                val status = verifierOutcomes.getValue(module).fullPlanStatus
                val rejection = if (status == VerificationSessionStatus.FAILED) {
                    VerifierRejection.entries.singleOrNull { it.module == module }?.name
                        ?: RevocationCheck.entries.single { it.module == module }.name
                } else null
                RequiredOutcome(verifierStatus = status.name, verifierRejection = rejection)
            }
            Role.VCI_ISSUER -> error("Issuer has its own evidence policy")
        }
    }

    data class RequiredOutcome(
        val walletStatus: String? = null,
        val verifierStatus: String? = null,
        val verifierRejection: String? = null,
    )

    data class Case(val module: String, val variant: JsonObject)

    private val vciFixed = mapOf(
        "fapi_request_method" to "unsigned", "sender_constrain" to "dpop",
        "fapi_profile" to "vci_haip", "vci_grant_type" to "authorization_code",
        "authorization_request_type" to "simple", "client_auth_type" to "client_attestation",
        "fapi_client_type" to "plain_oauth", "fapi_response_mode" to "plain_response",
        "grant_management" to "disabled",
    )

    private val expected: Map<Profile, List<Case>> by lazy {
        val path = "/haip/expected-cases-${FullPlanEvidence.SUITE_VERSION}.csv"
        val lines = checkNotNull(javaClass.getResourceAsStream(path)).bufferedReader().use { it.readLines() }
        val fields = lines.first().split(',')
        val rows = lines.drop(1).map { line ->
            // The checked-in format contains only unquoted identifiers and paths.
            val values = line.split(',')
            check('"' !in line && fields.size == values.size)
            val row = fields.zip(values).toMap()
            val name = row.getValue("plan")
            val selectors = buildJsonObject {
                put("credential_format", row.getValue("credential_format"))
                if (name == VCI_WALLET) {
                    put("vci_authorization_code_flow_variant", row.getValue("vci_authorization_code_flow_variant"))
                    // Wallet initiation has no offer. The suite still consumes the by_value default.
                    put("vci_credential_offer_variant", row.getValue("vci_credential_offer_variant").ifEmpty { "by_value" })
                } else {
                    put("response_mode", row.getValue("response_mode"))
                }
            }
            val axes = buildJsonObject {
                selectors.forEach { (key, value) -> put(key, value) }
                if (name == VCI_WALLET) {
                    vciFixed.forEach { (key, value) -> put(key, value) }
                    put("vci_credential_issuance_mode", row.getValue("vci_credential_issuance_mode"))
                    put("vci_credential_encryption", row.getValue("vci_credential_encryption"))
                } else {
                    put("vp_profile", "haip")
                    put("client_id_prefix", row.getValue("client_id_prefix"))
                    put("request_method", row.getValue("request_method"))
                    if (name == VP_WALLET) put("credential_type", row.getValue("credential_type"))
                }
            }
            Profile(name, selectors) to Case(row.getValue("test_module"), axes)
        }
        check(rows.distinct().size == rows.size) { "Duplicate reference cases in $path" }
        rows.groupBy({ it.first }, { it.second })
    }

    fun requirePlan(requestedName: String, variant: String?, plan: CreateTestPlanResponse): Profile {
        check(plan.name == requestedName) { "Suite returned a different plan name" }
        val profile = Profile(requestedName, Json.decodeFromString<JsonObject>(checkNotNull(variant)))
        val required = checkNotNull(expected[profile]) { "Unknown HAIP profile for ${profile.role.directoryName}" }
        val observed = plan.modules.map { Case(it.testModule, profile.effective(it)) }
        check(observed.groupingBy { it }.eachCount() == required.groupingBy { it }.eachCount()) {
            val missing = required - observed.toSet()
            "Plan ${plan.id} inventory mismatch. Expected ${required.size}, received ${observed.size}, " +
                "missing ${missing.size}, unexpected ${observed.size - observed.distinct().count { it in required }}. " +
                "First missing case ${missing.firstOrNull() ?: "none"}"
        }
        return profile
    }

    fun requireProfiles(role: Role, profiles: List<Profile>) {
        val required = expected.keys.filter { it.role == role }
        check(required.isNotEmpty() && profiles.size == required.size && profiles.toSet() == required.toSet()) {
            "Incomplete or repeated ${role.directoryName} profiles. Expected ${required.size}, received ${profiles.size}. " +
                "Missing selectors ${(required - profiles.toSet()).map { it.selectors }}"
        }
    }
}
