package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.Oid4vpWalletVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletVariant
import id.walt.openid4vp.conformance.testplans.runner.WalletTestPlanRunner
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WalletTestPlanRunnerTest {
    @Test
    fun reportsObservedWalletOutcomeAndPreservesSuiteEvidence() = runTest {
        data class Module(
            val name: String,
            val walletStatus: HttpStatusCode? = null,
            val suiteStatus: String = "FINISHED",
            val verdict: String = "PASSED",
            val responseFields: String? = null,
            val responseSource: String = "ExtractAuthorizationEndpointResponseFromFormBody",
        )

        val modules = listOf(
            Module("oid4vp-1final-wallet-happy-flow", HttpStatusCode.OK, responseFields = """"vp_token":{}"""),
            Module("oid4vp-1final-wallet-negative-test-required-non-matching-credential", HttpStatusCode.OK,
                responseFields = """"error":"access_denied""""),
            Module("oid4vp-1final-wallet-encrypted-evidence", HttpStatusCode.OK,
                responseFields = """"claims":{"vp_token":{"pid":["synthetic-presentation"]}}""",
                responseSource = "net.openid.conformance.condition.client.DecryptResponse"),
            Module("oid4vp-1final-wallet-negative-test-encrypted-refusal", HttpStatusCode.OK,
                responseFields = """"claims":{"error":"access_denied"}""", responseSource = "DecryptResponse"),
            Module("oid4vp-1final-wallet-negative-test-invalid-client-id-prefix", HttpStatusCode.BadRequest),
            Module("oid4vp-1final-wallet-fewer-claims-than-available", HttpStatusCode.BadRequest),
            Module("oid4vp-1final-wallet-pid-claims-path-object-member", HttpStatusCode.OK),
            Module("oid4vp-1final-wallet-optional-credential-set", suiteStatus = "INTERRUPTED", verdict = "WARNING"),
            Module("oid4vp-1final-wallet-all-mandatory-claims", verdict = "SKIPPED"),
            Module("oid4vp-1final-wallet-no-claims-in-dcql-query"),
        ).associateBy(Module::name)
        val excluded = modules.keys.last()
        val visited = mutableSetOf<String>()
        val created = mutableSetOf<String>()
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val time = "2026-01-01T00:00:00Z"
        val reportRoot = Files.createTempDirectory("vp-wallet-runner-report")
        val plan = Oid4vpWalletVariantPlan(
            WalletVariant("sd_jwt_vc", "x509_hash", "request_uri_signed", "direct_post.jwt", "haip"),
            "https://wallet.example", "suite.example", 443,
        )
        try {
            HttpClient(MockEngine { request ->
                val path = request.url.encodedPath
                val id = path.substringAfterLast('/')
                when {
                    path == "/api/plan" -> {
                        val listed = modules.keys.joinToString(",") { """{"testModule":"$it"}""" }
                        respond("""{"id":"plan","name":"wallet","modules":[$listed]}""", headers = headers)
                    }
                    path == "/api/runner/available" -> respond(
                        """[{"testName":"$excluded","variants":{"response_mode":{"variantValues":{"dc_api.jwt":{}}}}}]""",
                        headers = headers,
                    )
                    path == "/api/runner" -> {
                        val name = requireNotNull(request.url.parameters["test"])
                        created += name
                        respond("""{"id":"$name","name":"$name","url":"https://suite.example/test/$name"}""", headers = headers)
                    }
                    path.startsWith("/api/info/") -> {
                        val module = modules.getValue(id)
                        val waiting = module.walletStatus != null && id !in visited
                        val status = if (waiting) "WAITING" else module.suiteStatus
                        respond("""{"_id":"$id","testId":"$id","testName":"$id","variant":{},"started":"$time",
                            "config":{},"owner":{"iss":"local","sub":"test"},"planId":"plan",
                            "status":"$status","result":"${module.verdict}","version":"test"}""", headers = headers)
                    }
                    path.endsWith("/visit") -> {
                        visited += path.substringBeforeLast('/').substringAfterLast('/')
                        respond("{}")
                    }
                    path.startsWith("/api/log/") -> {
                        val module = modules.getValue(id)
                        val fields = module.responseFields
                        val body = if (fields == null) "[]" else
                            """[{"src":"${module.responseSource}","result":"SUCCESS",$fields}]"""
                        respond(body, headers = headers)
                    }
                    path.startsWith("/api/runner/") -> respond(
                        """{"id":"$id","name":"$id","created":"$time","updated":"$time","owner":{"iss":"local","sub":"test"},
                            "browser":{"show_qr_code":false,"urls":["https://wallet.example/$id"]},"exposed":{}}""",
                        headers = headers,
                    )
                    request.url.host == "wallet.example" -> {
                        val status = requireNotNull(modules.getValue(id).walletStatus)
                        respond(if (status == HttpStatusCode.OK) """{"transmission_success":true}""" else "{}", status)
                    }
                    else -> error("Unexpected fixture request: $path")
                }
            }) {
                install(ContentNegotiation) { json() }
            }.use { client ->
                val results = WalletTestPlanRunner(
                    plan, client, "suite.example", 443,
                    conformance = ConformanceInterface("suite.example", 443, client),
                    reportRoot = reportRoot.toString(),
                ).test()
                assertEquals(modules.keys - excluded, created)
                assertEquals(listOf("PRESENTED", "REJECTED", "PRESENTED", "REJECTED", "REJECTED", "REJECTED", "DELIVERED", null, null, null), results.map { it.walletStatus })
                assertEquals(listOf("PASSED", "PASSED", "PASSED", "PASSED", "PASSED", "PASSED", "PASSED", "WARNING", "SKIPPED", null),
                    results.map { it.conformanceResult })
                assertEquals(listOf("FINISHED", "FINISHED", "FINISHED", "FINISHED", "FINISHED", "FINISHED", "FINISHED", "INTERRUPTED", "FINISHED", null),
                    results.map { it.conformanceStatus })
                // The CI applicability filter can exclude this case. Full-plan mode still needs a real execution.
                assertEquals(true, results.last().isAccepted(mode = ConformanceExecutionMode.CI))
                assertEquals(listOf(true, true, true, true, true, false, false, false, false, false),
                    results.map { it.isAccepted(mode = ConformanceExecutionMode.FULL_PLAN) })
                val report = Files.readString(reportRoot.resolve("vp-wallet/results.json"))
                val rows = Json.decodeFromString<List<ConformanceReportWriter.Entry>>(report)
                assertNull(rows.single { it.name.endsWith("/$excluded") }.logUrl)
                assertNotNull(rows.single { it.suiteStatus == "FINISHED" && it.suiteResult == "SKIPPED" }.logUrl)
                val mismatch = rows.single { it.name.endsWith("/oid4vp-1final-wallet-fewer-claims-than-available") }
                assertFalse(mismatch.accepted)
                assertEquals("Expected wallet outcome PRESENTED, observed REJECTED", mismatch.error)
            }
        } finally {
            reportRoot.toFile().deleteRecursively()
        }
    }
}
