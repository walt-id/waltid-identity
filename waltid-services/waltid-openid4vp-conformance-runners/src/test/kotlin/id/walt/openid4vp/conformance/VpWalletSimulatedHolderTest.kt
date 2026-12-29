package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.adapter.HolderPrompt
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.FullPlanEvidence
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test

/** Separate local regression task. The SDK still validates the request and produces the reply. */
class VpWalletSimulatedHolderTest {
    @Test
    fun simulatedHolderDecisions() {
        SimulatedHolder.requireLocal(System.getenv())
        ConformanceInterface("localhost", 8443).use { suite ->
            val holder = SimulatedHolder(suite::getTestRunInfo)
            val runner = VpWalletConformanceTests()
            runner.runWalletPlans(dcApi = false, simulation = holder)
            runner.runWalletPlans(dcApi = true, simulation = holder)
        }
    }
}

internal class SimulatedHolder(private val lookup: suspend (String) -> TestRunInfo) : HolderPrompt {
    private data class Case(val mode: String, val module: String, val format: String, val method: String)

    private val decisions = mutableMapOf<Case, String>()

    fun modules(mode: String) = errors.keys.filter { it.first == mode }.map { it.second }.toSet()

    override suspend fun notifyVerifier(testId: String, responseMode: String, error: OID4VPErrorCode): Boolean {
        if (!testId.matches(Regex("[a-zA-Z0-9_-]{1,80}")) || testId in decisions.values) return false
        val test = lookup(testId)
        if (test.id != testId || test.testId != testId || test.status != "WAITING" ||
            test.version != FullPlanEvidence.SUITE_VERSION || errors[responseMode to test.testName] != error) return false

        fun axis(key: String) = test.variant[key]?.jsonPrimitive?.content
        val method = axis("request_method") ?: return false
        val format = axis("credential_format") ?: return false
        val unsigned = method == "request_uri_unsigned"
        if (axis("response_mode") != responseMode || axis("vp_profile") != "haip" ||
            axis("client_id_prefix") != (if (unsigned) "web-origin" else "x509_hash") ||
            format !in setOf("sd_jwt_vc", "iso_mdl")) return false
        val allowed = when {
            responseMode == HTTP -> method == "request_uri_signed"
            unsigned -> error == OID4VPErrorCode.ACCESS_DENIED
            else -> method in setOf("request_uri_signed", "request_uri_multisigned")
        }
        val case = Case(responseMode, test.testName, format, method)
        if (!allowed || case in decisions) return false
        decisions[case] = testId
        println("Simulated holder: $testId $responseMode ${error.code}")
        return true
    }

    fun checkResults(results: List<TestPlanResult>, dcApi: Boolean) {
        val mode = if (dcApi) DC else HTTP
        val count = if (dcApi) 20 else 4
        val ids = decisions.filterKeys { it.mode == mode }.values.toSet()
        check(results.size == count && ids.size == count && ids == results.map { it.conformanceTestId }.toSet()) {
            "Expected $count distinct simulated $mode decisions matching the suite tests"
        }
    }

    companion object {
        private const val HTTP = "direct_post.jwt"
        private const val DC = "dc_api.jwt"
        private const val PREFIX = "oid4vp-1final-wallet-negative-test-"
        private val errors = mapOf(
            (HTTP to PREFIX + "missing-nonce") to OID4VPErrorCode.INVALID_REQUEST,
            (HTTP to PREFIX + "unknown-transaction-data-type") to OID4VPErrorCode.INVALID_TRANSACTION_DATA,
            (DC to PREFIX + "required-non-matching-credential") to OID4VPErrorCode.ACCESS_DENIED,
            (DC to PREFIX + "claim-not-in-credential") to OID4VPErrorCode.ACCESS_DENIED,
            (DC to PREFIX + "missing-request-object-typ") to OID4VPErrorCode.INVALID_REQUEST,
            (DC to PREFIX + "invalid-request-object-typ") to OID4VPErrorCode.INVALID_REQUEST,
        )

        fun requireLocal(env: Map<String, String>) {
            require(ConformanceExecutionMode.fromEnvironment(env) == ConformanceExecutionMode.FULL_PLAN &&
                env["CONFORMANCE_HOST"] == "localhost" && env["CONFORMANCE_PORT"] == "8443" &&
                env["CONFORMANCE_ADAPTER_HOST"] == "127.0.0.1" &&
                env["CONFORMANCE_VP_WALLET_ADAPTER_URL"].isNullOrBlank() &&
                env["CONFORMANCE_HOLDER_SOCKET"].isNullOrBlank()) {
                "Simulated holder requires the local suite, a loopback adapter and no manual prompt"
            }
        }
    }
}
