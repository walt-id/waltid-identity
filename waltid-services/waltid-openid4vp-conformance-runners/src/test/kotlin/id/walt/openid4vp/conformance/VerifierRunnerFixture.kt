package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode.FULL_PLAN
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierStatusEvidence
import id.walt.openid4vp.conformance.testplans.runner.TestPlanRunner
import id.walt.verifier2.data.Verification2Session
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Feed the public session view through the real runner with a simulated passing suite. */
internal suspend fun Oid4vpVerifierVariantPlan.runWithPassingSuite(
    root: Path,
    module: String,
    session: Verification2Session,
    present: suspend (VerifierStatusEvidence) -> Unit = {},
): TestPlanResult {
    val info = TestRunInfo(
        id = "instance", testId = "instance", testName = module, variant = variant.testPlanCreationVariant(),
        started = Instant.parse("2026-01-01T00:00:00Z"), config = JsonObject(emptyMap()),
        owner = TestRunInfo.Owner("local", "test"), planId = "plan", status = "WAITING", result = null, version = "5.3.4",
    )
    var presented = false
    val evidence = VerifierStatusEvidence()
    return HttpClient(MockEngine { request ->
        val body = when (request.url.encodedPath) {
            "/api/runner" -> {
                assertEquals(module, request.url.parameters["test"])
                """{"id":"instance","name":"$module","url":"https://suite.example/test"}"""
            }
            "/api/info/instance" -> Json.encodeToString(
                if (presented) info.copy(status = "FINISHED", result = "PASSED") else info,
            )
            "/api/runner/instance" -> """{"id":"instance","name":"$module","created":"${info.started}","updated":"${info.started}",
                "owner":{"iss":"local","sub":"test"},"browser":{"show_qr_code":false},
                "exposed":{"authorization_endpoint":"https://suite.example/authorize"}}"""
            "/verification-session/create" ->
                """{"sessionId":"${session.id}","bootstrapAuthorizationRequestUrl":"https://suite.example/present"}"""
            "/present" -> {
                present(evidence)
                presented = true
                "{}"
            }
            "/verification-session/${session.id}/info" -> Json.encodeToString(session.publicView())
            else -> error("Unexpected request")
        }
        respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
    }) {
        install(ContentNegotiation) { json() }
        defaultRequest { contentType(ContentType.Application.Json) }
    }.use { client ->
        val runner = TestPlanRunner(
            config, client, "suite.example", 443,
            statusEvidence = evidence,
            conformance = ConformanceInterface("suite.example", 443, client), conformanceHttp = client,
        )
        val result = runner.runModuleRetryingTransport(
            info.planId, 0, Module(module, variant = info.variant), FULL_PLAN, root.toString(),
        )
        assertTrue(presented)
        assertEquals("instance", result.conformanceTestId)
        assertEquals("FINISHED", result.conformanceStatus)
        assertEquals("PASSED", result.conformanceResult)
        result
    }
}
