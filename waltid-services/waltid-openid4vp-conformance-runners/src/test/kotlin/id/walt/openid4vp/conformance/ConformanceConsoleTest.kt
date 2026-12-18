package id.walt.openid4vp.conformance

import id.walt.commons.testing.E2ETest
import id.walt.openid4vp.conformance.adapter.VciWalletConformanceAdapter
import id.walt.openid4vp.conformance.adapter.VpWalletConformanceAdapter
import id.walt.openid4vp.conformance.adapter.VpWalletHttpObserver
import id.walt.openid4vp.conformance.testplans.conformanceHttpClient
import id.walt.openid4vp.conformance.testplans.conformanceStep
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.plans.vci.wallet.VciWalletTestPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletTestPlan
import id.walt.openid4vp.conformance.testplans.runner.TestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.VciWalletTestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.WalletTestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.req.TestPlanConfiguration
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.Verification2Session
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.ServerSocket
import java.nio.file.Path
import kotlin.test.*

@ResourceLock(Resources.SYSTEM_OUT)
@ResourceLock(Resources.SYSTEM_ERR)
class ConformanceConsoleTest {
    @TempDir lateinit var reports: Path
    private val httpWallet = VpWalletHttpObserver()

    private val config = Json.decodeFromString<JsonObject>("""{
        "client":{"jwks":{"keys":[{"d":"CANARY-primary"}]}},
        "client2":{"jwks":{"keys":[{"d":"CANARY-secondary"}]}},
        "description":"CANARY-description"
    }""")
    private val setup = CrossDeviceFlowSetup(GeneralFlowConfig())

    @Test
    fun vpWalletFollowsRedirectAndSubmitsFragmentWithoutPrintingTheRequestOrKeys() = runTest {
        val plan = object : WalletTestPlan {
            override val planName = "oid4vp-1final-wallet-haip-test-plan"
            override val description = "CANARY-description"
            override val walletApiUrl = "https://wallet.example/CANARY-endpoint"
            override val variant = mapOf("vp_profile" to "haip", "extra" to "CANARY-variant")
            override val axisValues = variant
            override val configuration = config
        }
        runFixture("oid4vp-1final-wallet-happy-flow", "PRESENTED") { client, suite ->
            WalletTestPlanRunner(plan, client, "suite.example", 443, httpWallet = httpWallet,
                conformance = suite, reportRoot = reports.toString()).test().single().walletStatus
        }
    }

    @Test
    fun vciWalletKeepsHttpStatusWithoutPrintingOfferOrCredentialResponse() = runTest {
        val plan = object : VciWalletTestPlan {
            override val description = "CANARY-description"
            override val variant = mapOf(
                "vci_authorization_code_flow_variant" to "issuer_initiated",
                "client_auth_type" to "CANARY-auth",
                "extra" to "CANARY-variant",
            )
            override val configuration = config
        }
        runFixture("oid4vci-1_0-wallet-test-happy-flow", "HTTP 200") { client, suite ->
            // This fixture returns a credential canary instead of a storage receipt.
            assertFailsWith<IllegalStateException> {
                VciWalletTestPlanRunner(plan, "suite.example", 443, client,
                    conformance = suite, reportRoot = reports.toString()).test()
            }.message
        }
    }

    @Test
    fun verifierPresentsRequestWithoutDumpingSessionOrStatusReason() = runTest {
        val plan = TestPlanConfiguration(
            testPlanCreationUrl = { append("variant", "CANARY-variant") },
            testPlanCreationConfiguration = config,
            verificationSessionSetup = setup,
        )
        runFixture("oid4vp-1final-verifier-happy-flow", "SUCCESSFUL") { client, suite ->
            TestPlanRunner(plan, client, "suite.example", 443, conformance = suite,
                conformanceHttp = client).test().single().verifierStatus?.name
        }
    }

    @Test
    fun vpAdapterRelaysRefusalWithoutPrintingAuthorizationQueryOrResponseBody() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val adapter = VpWalletConformanceAdapter("https://wallet.example/CANARY-endpoint", port, "CANARY-wallet")
        val output = captureConsole {
            HttpClient(MockEngine {
                respond("CANARY-refusal", HttpStatusCode.BadRequest)
            }) { install(ContentNegotiation) { json() } }.use { backend ->
                try {
                    adapter.start(backend)
                    HttpClient().use { client ->
                        val response = client.get("${adapter.authorizationEndpoint}?request=CANARY-request")
                        assertEquals(HttpStatusCode.BadRequest, response.status)
                        assertTrue(response.bodyAsText() == "CANARY-refusal")
                    }
                } finally {
                    adapter.stop()
                }
            }
        }
        assertTrue("HTTP 400" in output)
    }

    @Test
    fun callbackAndHarnessKeepParametersReturnValuesAndExceptionBodiesOutOfOutput() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val adapter = VciWalletConformanceAdapter(adapterPort = port, walletId = "CANARY-wallet")
        val harness = E2ETest("127.0.0.1", port, failEarly = true)
        val output = captureConsole {
            harness.conformanceHttpClient().use { client ->
                try {
                    adapter.start(client)
                    val value = harness.conformanceStep("Receive callback") {
                        assertEquals(HttpStatusCode.OK, client.get("/callback?code=CANARY-code&state=CANARY-state").status)
                        assertEquals(HttpStatusCode.BadRequest, client.get("/callback?error=CANARY-error").status)
                        "CANARY-result"
                    }
                    assertTrue(value == "CANARY-result")
                    val failure = assertFailsWith<IllegalStateException> {
                        harness.conformanceStep("Import key") { error("CANARY-exception") }
                    }
                    assertFalse("CANARY" in failure.stackTraceToString())
                } finally {
                    adapter.stop()
                }
            }
        }
        assertTrue("Auth callback received" in output)
    }

    /** Exercise the real suite requests and runner summaries against in-memory endpoints. */
    private suspend fun runFixture(
        module: String,
        expectedProgress: String,
        run: suspend (HttpClient, ConformanceInterface) -> String?,
    ) {
        var delivered = false
        val offer = """{"credential_issuer":"https://suite.example","credential_configuration_ids":["CANARY-offer"]}"""
        val time = "2026-01-01T00:00:00Z"
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val client = HttpClient(MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/api/plan" -> {
                    val posted = request.body.toByteArray().decodeToString()
                    check("CANARY-primary" in posted && "CANARY-secondary" in posted)
                    """{"id":"plan-id","name":"CANARY-plan","modules":[{"testModule":"$module"}]}"""
                }
                "/api/runner/available" -> "[]"
                "/api/runner" -> """{"id":"test-id","name":"$module","url":"https://suite.example/CANARY-created"}"""
                "/api/info/test-id" -> """{"_id":"test-id","testId":"test-id","testName":"$module","variant":{},
                    "started":"$time","config":{},"owner":{"iss":"local","sub":"test"},"planId":"plan-id",
                    "status":"${if (delivered) "FINISHED" else "WAITING"}","result":"PASSED","version":"test"}"""
                "/api/runner/test-id" -> """{"id":"test-id","name":"$module","created":"$time","updated":"$time",
                    "owner":{"iss":"local","sub":"test"},"browser":{"show_qr_code":false,
                    "urls":["https://wallet.example/CANARY-endpoint?state=CANARY-state&credential_offer=${offer.encodeURLParameter()}"]},
                    "exposed":{"authorization_endpoint":"https://suite.example/CANARY-authorization"}}"""
                "/api/runner/browser/test-id/visit" -> "{}"
                "/api/log/test-id" -> """[{"testId":"test-id","src":"ExtractAuthorizationEndpointResponse","result":"SUCCESS","vp_token":"CANARY-vp"}]"""
                "/openid4vp/authorize" -> {
                    val result = WalletPresentResult(transmissionSuccess = true,
                        redirectTo = "https://suite.example/redirect?code=CANARY-code#CANARY-fragment")
                    httpWallet.receiveFixture(request).returned(result)
                    Json.encodeToString(result)
                }
                "/redirect" -> "xhr.open('POST', 'https://suite.example/submit?state=CANARY-submit', true)"
                "/submit" -> {
                    delivered = request.body.toByteArray().decodeToString() == "#CANARY-fragment"
                    "{}"
                }
                "/credential-offer" -> {
                    delivered = request.url.parameters["credential_offer"] == offer
                    "Wallet SDK CANARY-credential"
                }
                "/verification-session/create" -> """{"sessionId":"session","bootstrapAuthorizationRequestUrl":"https://suite.example/present?request=CANARY-request"}"""
                "/present" -> {
                    delivered = request.url.parameters["request"] == "CANARY-request"
                    "CANARY-presentation"
                }
                "/verification-session/session/info" -> Json.encodeToString(Verification2Session(
                    setup = setup, status = Verification2Session.VerificationSessionStatus.SUCCESSFUL,
                    authorizationRequest = AuthorizationRequest(), authorizationRequestUrl = null,
                    requestMode = Verification2Session.RequestMode.URL_ENCODED, statusReason = "CANARY-reason",
                ))
                else -> error("Unexpected fixture request")
            }
            respond(body, headers = headers)
        }) {
            install(ContentNegotiation) { json() }
            defaultRequest { contentType(ContentType.Application.Json) }
        }
        val output = captureConsole {
            client.use {
                assertNotNull(run(it, ConformanceInterface("suite.example", 443, it)))
            }
        }
        assertTrue(delivered)
        for (field in listOf("plan-id", "test-id", module, "PASSED", expectedProgress)) {
            assertTrue(field in output, "Missing safe progress field $field")
        }
    }

    private suspend fun captureConsole(block: suspend () -> Unit): String {
        val out = System.out
        val err = System.err
        val bytes = ByteArrayOutputStream()
        PrintStream(bytes, true, Charsets.UTF_8).use { stream ->
            try {
                System.setOut(stream)
                System.setErr(stream)
                block()
            } finally {
                System.setOut(out)
                System.setErr(err)
            }
        }
        return bytes.toString(Charsets.UTF_8).also { assertFalse("CANARY" in it, "Sensitive console output") }
    }
}
