package id.walt.openid4vp.conformance

import id.walt.openid4vp.clientidprefix.ClientIdError
import id.walt.openid4vp.conformance.adapter.HttpWalletOutcome.LocalRejection
import id.walt.openid4vp.conformance.adapter.VpWalletHttpObserver
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.Oid4vpWalletVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletVariant
import id.walt.openid4vp.conformance.testplans.runner.WalletTestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.matchesHttpRejection
import id.waltid.openid4vp.wallet.ConflictingPresentationDestinationsException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.InvalidTransactionDataException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.MissingNonceException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.InvalidRequestObjectTypeException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.RequestObjectClientIdMismatchException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.SignedAuthorizationRequestValidationException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WalletTestPlanRunnerTest {
    private val plan = Oid4vpWalletVariantPlan(
        WalletVariant("sd_jwt_vc", "x509_hash", "request_uri_signed", "direct_post.jwt", "haip"),
        "https://wallet.example/authorize", "suite.example", 443,
    )

    @Test
    fun signedDnsRedirectRejectionOnlyExplainsTheExtraRedirectUri() {
        val invocation = VpWalletHttpObserver.Invocation(Url("https://wallet.example/authorize"))
        invocation.failed(SignedAuthorizationRequestValidationException(
            ClientIdError.RedirectUriHostMismatch("verifier.example", "suite.example")
        ))
        val rejection = LocalRejection.REDIRECT_HOST_MISMATCH
        assertEquals(rejection, invocation.outcome)
        val prefix = "oid4vp-1final-wallet-negative-test-"
        val module = prefix + "redirect-uri-with-direct-post"
        fun variant(client: String, mode: String = "direct_post", method: String = "request_uri_signed") =
            Oid4vpWalletVariantPlan(
                WalletVariant("sd_jwt_vc", client, method, mode, "plain_vp"),
                "https://wallet.example/authorize", "suite.example", 443,
            )
        for (mode in listOf("direct_post", "direct_post.jwt")) {
            val dns = variant("x509_san_dns", mode)
            assertEquals(true, dns.matchesHttpRejection(module, rejection))
            assertFalse(dns.matchesHttpRejection(prefix + "missing-nonce", rejection))
            assertFalse(dns.matchesHttpRejection(prefix + "mismatched-client-id", rejection))
        }
        assertFalse(variant("x509_hash").matchesHttpRejection(module, rejection))
        assertFalse(variant("decentralized_identifier").matchesHttpRejection(module, rejection))
        assertFalse(variant("redirect_uri", method = "request_uri_unsigned").matchesHttpRejection(module, rejection))
        assertFalse(plan.matchesHttpRejection(module, rejection))
    }

    @Test
    fun onlyTheExpectedLocalFailureCanExplainANegativeRequest() {
        val unsigned = Oid4vpWalletVariantPlan(
            WalletVariant("sd_jwt_vc", "redirect_uri", "request_uri_unsigned", "direct_post", "plain_vp"),
            "https://wallet.example/authorize", "suite.example", 443,
        )
        val prefix = "oid4vp-1final-wallet-negative-test-"
        assertEquals(true, unsigned.matchesHttpRejection(prefix + "invalid-client-id-prefix", LocalRejection.UNSIGNED_NOT_ALLOWED))
        assertFalse(unsigned.matchesHttpRejection(prefix + "invalid-client-id-prefix", LocalRejection.MISSING_NONCE))
        assertFalse(plan.matchesHttpRejection(prefix + "invalid-client-id-prefix", LocalRejection.UNSIGNED_NOT_ALLOWED))
        assertEquals(true, unsigned.matchesHttpRejection(prefix + "response-uri-not-client-id", LocalRejection.DESTINATION_MISMATCH))
        for (module in listOf("required-non-matching-credential", "claim-not-in-credential", "unrecognized")) {
            assertFalse(plan.matchesHttpRejection(prefix + module, LocalRejection.MISSING_NONCE))
            assertEquals(true, plan.matchesHttpRejection(prefix + module, null))
        }
    }

    @Test
    fun redirectsAndFragmentSubmissionsStayOnTheSuiteOrigin() = runTest {
        val visited = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            visited += request.url.host
            respond("xhr.open('POST', 'https://other.example/collect', true)")
        }).use { client ->
            val runner = WalletTestPlanRunner(plan, client, "suite.example", 443,
                conformance = ConformanceInterface("suite.example", 443, client))
            for (url in listOf("https://other.example/", "http://suite.example/", "https://suite.example:1234/")) {
                assertFailsWith<IllegalStateException> { runner.openWalletRedirect(url) }
            }
            assertEquals(emptyList(), visited)
            assertFailsWith<IllegalStateException> { runner.openWalletRedirect("https://suite.example/page#fragment") }
            assertEquals(listOf("suite.example"), visited)
        }
    }

    @Test
    fun reportsObservedWalletOutcomeAndPreservesSuiteEvidence() = runTest {
        data class Module(
            val name: String,
            val walletStatus: HttpStatusCode? = null,
            val suiteStatus: String = "FINISHED",
            val verdict: String = "PASSED",
            val responseFields: String? = null,
            val responseSource: String = "ExtractAuthorizationEndpointResponseFromFormBody",
            val logId: String = name,
            val localRejection: IllegalArgumentException? = null,
            val expected: String? = null,
            val accepted: Boolean = false,
        )

        val httpWallet = VpWalletHttpObserver()
        val modules = listOf(
            Module("oid4vp-1final-wallet-happy-flow", HttpStatusCode.OK, responseFields = """"vp_token":{"pid":["vp"]}""",
                expected = "PRESENTED", accepted = true),
            Module("oid4vp-1final-wallet-negative-test-required-non-matching-credential", HttpStatusCode.OK,
                responseFields = """"error":"access_denied"""", expected = "REJECTED", accepted = true),
            Module("oid4vp-1final-wallet-encrypted-evidence", HttpStatusCode.OK,
                responseFields = """"claims":{"vp_token":{"pid":["synthetic-presentation"]}}""",
                responseSource = "net.openid.conformance.condition.client.DecryptResponse",
                expected = "PRESENTED", accepted = true),
            Module("oid4vp-1final-wallet-negative-test-encrypted-refusal", HttpStatusCode.OK,
                responseFields = """"claims":{"error":"access_denied"}""", responseSource = "DecryptResponse",
                expected = "REJECTED", accepted = true),
            Module("oid4vp-1final-wallet-negative-test-required-claim", HttpStatusCode.OK,
                responseFields = """"error":"access_denied"""", expected = "REJECTED", accepted = true),
            Module("oid4vp-1final-wallet-negative-test-client-validation", HttpStatusCode.BadRequest,
                localRejection = UnsignedAuthorizationRequestNotAllowedException(),
                responseFields = """"msg":"local refusal"""", responseSource = "TestModule", expected = "REJECTED"),
            Module("oid4vp-1final-wallet-negative-test-mismatched-client-id", HttpStatusCode.BadRequest,
                localRejection = RequestObjectClientIdMismatchException(),
                responseFields = """"msg":"local refusal"""", responseSource = "TestModule",
                expected = "REJECTED", accepted = true),
            // Even the expected typed refusal cannot coexist with a delivered presentation.
            Module("oid4vp-1final-wallet-negative-test-invalid-request-object-signature", HttpStatusCode.BadRequest,
                localRejection = SignedAuthorizationRequestValidationException(ClientIdError.InvalidSignature),
                responseFields = """"vp_token":{"pid":["vp"]}""", expected = "REJECTED"),
            Module("oid4vp-1final-wallet-negative-test-missing-request-object-typ", HttpStatusCode.BadRequest,
                localRejection = InvalidRequestObjectTypeException(missing = true),
                responseFields = """"msg":"local refusal"""", responseSource = "TestModule",
                expected = "REJECTED", accepted = true),
            // A genuine rejection for the wrong reason must not pass even if the suite is green.
            Module("oid4vp-1final-wallet-negative-test-invalid-request-object-typ", HttpStatusCode.BadRequest,
                localRejection = InvalidRequestObjectTypeException(missing = true),
                responseFields = """"msg":"local refusal"""", responseSource = "TestModule",
                expected = "REJECTED"),
            Module("oid4vp-1final-wallet-negative-test-missing-nonce", HttpStatusCode.BadRequest,
                localRejection = MissingNonceException(), verdict = "REVIEW",
                responseFields = """"msg":"local refusal"""", responseSource = "TestModule", expected = "REJECTED"),
            Module("oid4vp-1final-wallet-negative-test-unknown-transaction-data-type", HttpStatusCode.BadRequest,
                localRejection = InvalidTransactionDataException("unknown"), verdict = "REVIEW",
                responseFields = """"msg":"local refusal"""", responseSource = "TestModule", expected = "REJECTED"),
            Module("oid4vp-1final-wallet-negative-test-redirect-uri-with-direct-post", HttpStatusCode.BadRequest,
                localRejection = ConflictingPresentationDestinationsException(), verdict = "REVIEW",
                responseFields = """"msg":"local refusal"""", responseSource = "TestModule", expected = "REJECTED"),
            Module("oid4vp-1final-wallet-negative-test-response-uri-not-client-id", HttpStatusCode.BadRequest,
                localRejection = ConflictingPresentationDestinationsException(), verdict = "REVIEW",
                responseFields = """"msg":"local refusal"""", responseSource = "TestModule", expected = "REJECTED"),
            Module("oid4vp-1final-wallet-negative-test-mixed", HttpStatusCode.OK,
                responseFields = """"error":"access_denied","vp_token":{"pid":["vp"]}""", expected = "DELIVERED"),
            Module("oid4vp-1final-wallet-negative-test-other-case", HttpStatusCode.OK,
                responseFields = """"error":"invalid_request"""", logId = "another-case", expected = "DELIVERED"),
            Module("oid4vp-1final-wallet-negative-test-upstream-error", HttpStatusCode.UnprocessableEntity,
                responseFields = """"error":"invalid_request""""),
            Module("oid4vp-1final-wallet-negative-test-invalid-client-id-prefix", HttpStatusCode.BadRequest),
            Module("oid4vp-1final-wallet-fewer-claims-than-available", HttpStatusCode.BadRequest),
            Module("oid4vp-1final-wallet-pid-claims-path-object-member", HttpStatusCode.OK, expected = "DELIVERED"),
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
                            """[{"testId":"${module.logId}","src":"${module.responseSource}","result":"SUCCESS",$fields}]"""
                        respond(body, headers = headers)
                    }
                    path.startsWith("/api/runner/") -> respond(
                        """{"id":"$id","name":"$id","created":"$time","updated":"$time","owner":{"iss":"local","sub":"test"},
                            "browser":{"show_qr_code":false,"urls":["https://wallet.example/authorize?state=$id"]},"exposed":{}}""",
                        headers = headers,
                    )
                    path == "/openid4vp/authorize" -> {
                        val module = modules.getValue(requireNotNull(request.url.parameters["state"]))
                        val status = requireNotNull(module.walletStatus)
                        if (module.localRejection != null) {
                            httpWallet.receiveFixture(request).failed(module.localRejection)
                        } else if (status == HttpStatusCode.OK) {
                            httpWallet.receiveFixture(request).returned(WalletPresentResult(transmissionSuccess = true))
                        }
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
                    reportRoot = reportRoot.toString(), httpWallet = httpWallet,
                ).test()
                assertEquals(modules.keys - excluded, created)
                assertEquals(modules.size, results.size)
                modules.values.zip(results).forEach { (module, result) ->
                    assertEquals(module.expected, result.walletStatus, module.name)
                    assertEquals(module.verdict.takeUnless { module.name == excluded }, result.conformanceResult, module.name)
                    assertEquals(module.suiteStatus.takeUnless { module.name == excluded }, result.conformanceStatus, module.name)
                    assertEquals(module.accepted, result.isAccepted(mode = ConformanceExecutionMode.FULL_PLAN), module.name)
                }
                val reviews = results.filter { it.conformanceResult == "REVIEW" }
                assertEquals(4, reviews.size)
                for (result in reviews) {
                    val matchingCause = !result.testName.endsWith("-response-uri-not-client-id")
                    assertEquals(matchingCause, result.isAccepted(mode = ConformanceExecutionMode.CI), result.testName)
                }
                // The CI applicability filter can exclude this case. Full-plan mode still needs a real execution.
                assertEquals(true, results.last().isAccepted(mode = ConformanceExecutionMode.CI))
                val report = Files.readString(reportRoot.resolve("vp-wallet/results.json"))
                val rows = Json.decodeFromString<List<ConformanceReportWriter.Entry>>(report)
                assertNull(rows.single { it.name.endsWith("/$excluded") }.logUrl)
                assertNotNull(rows.single { it.suiteStatus == "FINISHED" && it.suiteResult == "SKIPPED" }.logUrl)
                val mismatch = rows.single { it.name.endsWith("/oid4vp-1final-wallet-fewer-claims-than-available") }
                assertFalse(mismatch.accepted)
                assertEquals("blocked", mismatch.status)
                assertNotNull(mismatch.error)
            }
        } finally {
            reportRoot.toFile().deleteRecursively()
        }
    }
}
