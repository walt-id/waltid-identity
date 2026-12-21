package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.adapter.DcApiWalletOutcome
import id.walt.openid4vp.conformance.adapter.VpWalletHttpObserver
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.FullPlanAttempts
import id.walt.openid4vp.conformance.report.FullPlanAttempts.Attempt
import id.walt.openid4vp.conformance.report.HaipInventory.RequiredOutcome
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.plans.vci.wallet.VciWalletTestPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.Oid4vpWalletVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletVariant
import id.walt.openid4vp.conformance.testplans.runner.TestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.VciWalletTestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.WalletTestPlanRunner
import id.walt.openid4vp.conformance.testplans.runner.req.TestPlanConfiguration
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.Verification2Session
import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.*
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class FullPlanAttemptsTest {
    @TempDir lateinit var root: Path
    private val full = ConformanceExecutionMode.FULL_PLAN
    private val setup = CrossDeviceFlowSetup(GeneralFlowConfig())
    private enum class Journey { VERIFIER, VP_WALLET, VP_DC_API, VCI_OFFER, VCI_SESSION }
    private val Journey.expected get() = when (this) {
        Journey.VERIFIER -> RequiredOutcome(verifierStatus = "SUCCESSFUL")
        Journey.VP_WALLET, Journey.VP_DC_API -> RequiredOutcome(walletStatus = "PRESENTED")
        Journey.VCI_OFFER, Journey.VCI_SESSION -> RequiredOutcome(walletStatus = "STORED")
    }

    private inner class Fixture(
        private val journey: Journey,
        private val preDispatchInterruptions: Int = 0,
        private val gateway: Boolean = true,
        private val failCreation: Boolean = false,
        private val resetOnDelivery: Boolean = false,
        private val cancelOnDelivery: Boolean = false,
        private val interruptAfterDelivery: Boolean = false,
        private val failedSessionReads: Int = 0,
        private val cancelSessionRead: Boolean = false,
        httpModule: String? = null,
        private val httpLog: String? = null,
        private val dcApiDecision: (() -> DcApiWalletOutcome)? = null,
        private val staleEnvelope: Boolean = false,
        private val staleDecryption: Boolean = false,
        private val finishDuringCancel: Boolean = false,
        private val verifierStatus: Verification2Session.VerificationSessionStatus =
            Verification2Session.VerificationSessionStatus.SUCCESSFUL,
    ) {
        val dir: Path = Files.createTempDirectory(root, "attempts-")
        val file: Path = dir.resolve("attempts/plan/0.json")
        val attempts: List<Attempt> get() {
            val text = Files.readString(file)
            assertFalse("CANARY" in text)
            return Json.decodeFromString(text)
        }
        var created = 0
        var delivered = 0
        var sessionReads = 0
        private val module = Module(
            httpModule ?: if (dcApiDecision != null) "oid4vp-1final-wallet-negative-test-example" else "test-module",
            variant = JsonObject(mapOf(
                "request_method" to JsonPrimitive(if (journey == Journey.VP_DC_API) "request_uri_unsigned" else "request_uri_signed")
            )),
        )
        private val id get() = "test-$created"

        suspend fun run(mode: ConformanceExecutionMode = full): TestPlanResult {
            val time = "2026-01-01T00:00:00Z"
            val offer = """{"credential_issuer":"https://suite.example/issue","credential_configuration_ids":["CANARY"]}"""
            val urls = if (journey == Journey.VCI_SESSION) "[]" else
                """["https://wallet.example/present?credential_offer=${offer.encodeURLParameter()}"]"""
            val dcData = if (journey == Journey.VP_DC_API) DcApiFixture().data else null
            val browserRequests = if (dcData != null)
                """[{"request":{"digital":{"requests":[{"protocol":"openid4vp-v1-unsigned","data":$dcData}]}},
                  "submitUrl":"https://suite.example/CANARY$BROWSER_SUBMIT_PATH"}]""" else "[]"
            var received: String? = null
            var cancelled = false
            val httpWallet = VpWalletHttpObserver()
            val client = HttpClient(MockEngine { request ->
                val body = when (request.url.encodedPath) {
                    "/api/runner" -> {
                        created++
                        if (failCreation) throw SocketException("Connection reset CANARY")
                        """{"id":"$id","name":"${module.testModule}","url":"https://suite.example/CANARY"}"""
                    }
                    "/api/info/$id" -> {
                        val status = when {
                            created <= preDispatchInterruptions -> "INTERRUPTED"
                            cancelled -> if (finishDuringCancel) "FINISHED" else "INTERRUPTED"
                            delivered == 0 -> "WAITING"
                            interruptAfterDelivery -> "INTERRUPTED"
                            else -> "FINISHED"
                        }
                        val verdict = if (status == "FINISHED") "\"PASSED\"" else "null"
                        """{"_id":"$id","testId":"$id","testName":"${module.testModule}","variant":{},"started":"$time",
                            "config":{"private":"CANARY"},"owner":{"iss":"local","sub":"test"},"planId":"plan",
                            "status":"$status","result":$verdict,"version":"test"}"""
                    }
                    "/api/runner/$id" -> if (request.method == HttpMethod.Delete) {
                        cancelled = true
                        "{}"
                    } else
                        """{"id":"$id","name":"${module.testModule}","created":"$time","updated":"$time",
                            "owner":{"iss":"local","sub":"test"},"browser":{"show_qr_code":false,
                            "urls":$urls,"browserApiRequests":$browserRequests},
                            "exposed":{"authorization_endpoint":"https://suite.example/authorize",
                            "credential_issuer":"https://suite.example/issue"}}"""
                    "/api/log/$id" -> httpLog ?: if (received != null) {
                        val value = Json.parseToJsonElement(requireNotNull(received)).jsonObject.getValue("data").jsonObject["response"]
                        val decrypted = if (dcApiDecision != null) "" else
                            """,{"testId":"$id","src":"DecryptResponse","result":"SUCCESS","value":${if (staleDecryption) null else value},
                                "claims":{"vp_token":{"pid":["CANARY"]}}}"""
                        """[{"testId":"$id","src":"ExtractVP1FinalBrowserApiResponse","result":"SUCCESS",
                            "api_result":${if (staleEnvelope) "{}" else received}}$decrypted]"""
                    } else """[{"testId":"$id","response_status_code":${if (gateway) 502 else 400},
                        "src":"ExtractAuthorizationEndpointResponse","result":"SUCCESS","vp_token":"CANARY"}]"""
                    "/api/runner/browser/$id/visit" -> "{}"
                    "/verification-session/create" ->
                        """{"sessionId":"session","bootstrapAuthorizationRequestUrl":"https://suite.example/present"}"""
                    "/CANARY$BROWSER_SUBMIT_PATH", "/present", "/openid4vp/authorize", "/credential-offer", "/issuance-session" -> {
                        delivered++
                        if (mode == full) {
                            assertEquals(id, attempts.last().testId)
                            assertTrue(attempts.last().dispatchStarted)
                        }
                        if (cancelOnDelivery) throw CancellationException("CANARY")
                        if (resetOnDelivery) throw SocketException("Connection reset CANARY")
                        if (journey == Journey.VP_DC_API) received = (request.body as TextContent).text
                        if (journey == Journey.VP_WALLET) {
                            httpWallet.receiveFixture(request).returned(WalletPresentResult(transmissionSuccess = true))
                        }
                        if (journey == Journey.VCI_SESSION || journey == Journey.VCI_OFFER) request.storedReceipt()
                        else """{"transmission_success":true}"""
                    }
                    "/verification-session/session/info" -> {
                        if (cancelSessionRead) throw CancellationException("CANARY")
                        if (++sessionReads <= failedSessionReads) throw SocketException("Connection reset CANARY")
                        Json.encodeToString(Verification2Session(
                            id = "session", setup = setup, status = verifierStatus,
                            authorizationRequest = AuthorizationRequest(), authorizationRequestUrl = null,
                            requestMode = Verification2Session.RequestMode.URL_ENCODED, statusReason = "CANARY",
                        ))
                    }
                    else -> error("Unexpected fixture request")
                }
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                defaultRequest { contentType(ContentType.Application.Json) }
            }
            return client.use {
                val suite = ConformanceInterface("suite.example", 443, client)
                val reportRoot = dir.toString()
                when (journey) {
                    Journey.VERIFIER -> TestPlanRunner(
                        TestPlanConfiguration({}, JsonObject(emptyMap()), verificationSessionSetup = setup),
                        client, "suite.example", 443, conformance = suite, conformanceHttp = client,
                    ).runModuleRetryingTransport("plan", 0, module, mode, reportRoot)
                    Journey.VP_WALLET, Journey.VP_DC_API -> WalletTestPlanRunner(
                        Oid4vpWalletVariantPlan(
                            WalletVariant("sd_jwt_vc", "x509_hash", "request_uri_signed",
                                if (journey == Journey.VP_DC_API) "dc_api.jwt" else "direct_post.jwt", "haip"),
                            "https://wallet.example/present", "suite.example", 443,
                        ),
                        client, "suite.example", 443,
                        httpWallet = httpWallet,
                        dcApiPresent = { protocol, data, origin ->
                            dcApiDecision?.invoke() ?: DcApiWalletOutcome.Fulfilled(DcApiWallet.buildResponse(
                                DcApiWallet.resolveRequest(protocol, data, origin), """{"pid":["CANARY"]}""",
                            ))
                        },
                        conformance = suite, reportRoot = reportRoot,
                    ).runModuleRetryingTransport("plan", 0, module, mode)
                    Journey.VCI_OFFER, Journey.VCI_SESSION -> VciWalletTestPlanRunner(
                        object : VciWalletTestPlan {
                            override val description = "VCI"
                            override val variant = mapOf("vci_authorization_code_flow_variant" to
                                if (journey == Journey.VCI_OFFER) "issuer_initiated" else "wallet_initiated")
                            override val configuration = JsonObject(emptyMap())
                        }, "suite.example", 443, client, conformance = suite, reportRoot = reportRoot,
                    ).runModule("plan", 0, module, mode)
                }
            }
        }
    }

    @Test
    fun haipHttpRefusalsRequireOneMatchingEncryptedErrorInFullPlans() = runTest {
        fun entry(source: String, fields: String, id: String = "test-1") =
            """{"testId":"$id","src":"$source","result":"SUCCESS",$fields}"""
        val source = "ExtractAuthorizationEndpointResponseFromFormBody"
        val signer = "SignRequestObjectIncludeX5cHeader"
        val signed = entry(signer, """"claims":{"state":"expected"}""")
        val form = entry(source, """"response":"CANARY"""")
        val plaintext = entry(source, """"error":"access_denied"""")
        fun decrypted(error: String, extra: String = "", id: String = "test-1", state: String? = "expected"): String {
            val echo = state?.let { ""","state":"$it"""" }.orEmpty()
            return entry("DecryptResponse", """"value":"CANARY","claims":{"error":"$error"$echo$extra}""", id)
        }
        suspend fun checkLog(
            module: String, log: String, accepted: Boolean, mode: ConformanceExecutionMode = full, request: String? = signed,
        ) {
            val result = Fixture(
                Journey.VP_WALLET, httpModule = "oid4vp-1final-wallet-negative-test-$module",
                httpLog = listOfNotNull(request, log).joinToString(",", "[", "]"),
            ).run(mode)
            assertEquals("PASSED", result.conformanceResult)
            assertEquals(accepted, result.isAccepted(mode = mode), module)
        }

        val denied = decrypted("access_denied")
        val missing = "required-non-matching-credential"
        checkLog(missing, "$form,$denied", true)
        checkLog("claim-not-in-credential", "$form,$denied", true)
        checkLog("missing-nonce", "$form,${decrypted("invalid_request")}", true)
        checkLog("redirect-uri-with-direct-post", "$form,${decrypted("invalid_request")}", true)
        checkLog("unknown-transaction-data-type", "$form,${decrypted("invalid_transaction_data")}", true)
        checkLog("missing-nonce", "$form,$denied", false)
        checkLog(missing, plaintext, true, ConformanceExecutionMode.CI, request = null)
        checkLog(missing, plaintext, false)
        checkLog(missing, "$form,$denied", false, request = null)
        checkLog(missing, "$form,$denied", false, request = "$signed,$signed")
        checkLog(missing, "$form,$denied", false, request = signed.replace("test-1", "another-test"))
        val noState = decrypted("access_denied", state = null)
        checkLog(missing, "$form,$noState", false)
        checkLog(missing, "$form,$noState", false, request = entry(signer, """"claims":{}"""))
        checkLog(missing, "$form,${decrypted("access_denied", state = "different")}", false)
        for (invalid in listOf("\" \"", "42", "null")) {
            checkLog(missing, "$form,$denied".replace("\"expected\"", invalid), false,
                request = signed.replace("\"expected\"", invalid))
        }
        checkLog(missing, "$form,$form,$denied", false)
        checkLog(missing, "$form,$denied,$denied", false)
        checkLog(missing, "$form,${denied.replace("CANARY", "different")}", false)
        checkLog(missing, "$form,${decrypted("access_denied", id = "unrelated")}", false)
        checkLog(missing, "$form,${decrypted("access_denied", ""","vp_token":{}""")}", false)
    }

    @Test
    fun dcApiCreditsOnlyTheReturnedWalletResponseCapturedForThisTest() = runTest {
        val denial = DcApiWalletOutcome.Fulfilled(DcApiWallet.buildErrorResponse(
            DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED, OID4VPErrorCode.ACCESS_DENIED,
        ))
        for (stale in listOf(false, true)) {
            val fixture = Fixture(Journey.VP_DC_API, dcApiDecision = { denial }, staleEnvelope = stale)
            val result = fixture.run()
            assertEquals(1, fixture.delivered)
            assertEquals(if (stale) "DELIVERED" else "REJECTED", result.walletStatus)
            assertEquals("REJECTED", fixture.attempts.single().expectedWalletStatus)
            assertEquals(result.walletStatus, fixture.attempts.single().walletStatus)
            assertEquals("PASSED", result.conformanceResult)
            assertEquals(!stale, result.isAccepted(mode = full))
        }
        val unrelated = Fixture(Journey.VP_DC_API, staleDecryption = true).run()
        assertEquals("DELIVERED", unrelated.walletStatus)
        assertFalse(unrelated.isAccepted(mode = full))
    }

    @Test
    fun dcApiHolderInteractionStaysBlockedEvenIfSuiteFinishesDuringCancellation() = runTest {
        val fixture = Fixture(Journey.VP_DC_API,
            dcApiDecision = { DcApiWalletOutcome.HolderInteractionRequired }, finishDuringCancel = true)
        val result = fixture.run()
        assertEquals(0, fixture.delivered)
        assertNull(result.walletStatus)
        assertNull(result.errorMessage)
        assertEquals("Wallet2 DC API requires holder interaction before replying", result.blockerReason)
        assertEquals("BLOCKED", fixture.attempts.single().outcome)
        assertEquals("PASSED", result.conformanceResult)
        assertFalse(result.isAccepted(mode = full))
    }

    @Test
    fun dcApiLocalAbortsAndHarnessFaultsNeverPostBrowserResults() = runTest {
        val abort = Fixture(Journey.VP_DC_API, dcApiDecision = { DcApiWalletOutcome.LocalAbort })
        val result = abort.run()
        assertEquals(0, abort.delivered)
        assertEquals("ABORTED", result.walletStatus)
        assertEquals("INTERRUPTED", abort.attempts.single().suiteStatus)
        assertEquals("INTERRUPTED", result.conformanceStatus)
        assertNull(result.conformanceResult)
        assertContains(assertNotNull(result.blockerReason), "rejection evidence")
        assertFalse(result.isAccepted(mode = full))
        val unknown = Fixture(Journey.VP_DC_API, dcApiDecision = { DcApiWalletOutcome.UnresolvedPreview },
            finishDuringCancel = true)
        val unresolved = unknown.run()
        assertEquals(0, unknown.delivered)
        assertNull(unresolved.walletStatus)
        assertEquals("BLOCKED", unknown.attempts.single().outcome)
        assertEquals("FINISHED", unresolved.conformanceStatus)
        assertEquals("PASSED", unresolved.conformanceResult)
        assertContains(assertNotNull(unresolved.blockerReason), "no typed decision")
        assertFalse(unresolved.isAccepted(mode = full))
        val fault = Fixture(Journey.VP_DC_API, dcApiDecision = { error("CANARY") }, finishDuringCancel = true)
        val failed = fault.run()
        assertEquals(0, fault.delivered)
        assertNull(failed.walletStatus)
        assertEquals("ERROR", fault.attempts.single().outcome)
        assertEquals("PASSED", failed.conformanceResult)
        assertFalse(failed.isAccepted(mode = full))
        assertFalse("CANARY" in failed.errorMessage.orEmpty())
    }

    @Test
    fun lostCreationResponseDoesNotCreateAnotherTest() = runTest {
        for (journey in Journey.entries) {
            val fixture = Fixture(journey, failCreation = true)
            val result = fixture.run()
            assertFalse(result.isAccepted(mode = full))
            assertEquals(1, fixture.created)
            assertEquals(0, fixture.delivered)
            assertEquals(Attempt(1, outcome = "BLOCKED", walletStatus = result.walletStatus,
                expectedWalletStatus = journey.expected.walletStatus), fixture.attempts.single())
        }
    }

    @Test
    fun onlyAGatewayInterruptionBeforeDispatchCanStartOneMoreAttempt() = runTest {
        for (journey in Journey.entries) {
            val fixture = Fixture(journey, preDispatchInterruptions = 1)
            val result = fixture.run()
            assertTrue(result.isAccepted(mode = full), journey.name)
            assertEquals(2, fixture.created)
            assertEquals(1, fixture.delivered)
            val rows = fixture.attempts
            assertEquals(2, rows.size)
            assertEquals(Attempt(1, "test-1", false, "GATEWAY_INTERRUPTION", "INTERRUPTED",
                expectedWalletStatus = journey.expected.walletStatus), rows.first())
            assertEquals("test-2", result.conformanceTestId)
            val seen = mutableSetOf(result.conformanceTestId)
            FullPlanAttempts.requireComplete(fixture.dir.toString(), "plan", 0, result.conformanceTestId, seen,
                setOf("test-1", "test-2"), journey.expected)
            assertEquals(setOf("test-1", "test-2"), seen)
        }
        for (gateway in listOf(false, true)) {
            val fixture = Fixture(Journey.VERIFIER, preDispatchInterruptions = 2, gateway = gateway)
            val result = fixture.run()
            assertEquals(if (gateway) 2 else 1, fixture.created)
            assertEquals(fixture.created, fixture.attempts.size)
            assertEquals(0, fixture.delivered)
            assertEquals("INTERRUPTED", result.conformanceStatus)
            assertEquals(fixture.attempts.last().testId, result.conformanceTestId)
            assertFalse(result.isAccepted(mode = full))
        }
    }

    @Test
    fun resetOrInterruptionAfterDeliveryPreservesTheKnownIdAndCannotReplay() = runTest {
        for (journey in Journey.entries) {
            for (reset in listOf(false, true)) {
                val fixture = Fixture(journey, resetOnDelivery = reset, interruptAfterDelivery = !reset)
                val result = fixture.run()
                assertFalse(result.isAccepted(mode = full))
                assertEquals(1, fixture.created)
                assertEquals(1, fixture.delivered)
                val attempt = fixture.attempts.single()
                assertEquals("test-1", result.conformanceTestId)
                assertEquals(result.conformanceTestId, attempt.testId)
                assertTrue(attempt.dispatchStarted)
                if (!reset) assertEquals("INTERRUPTED", attempt.suiteStatus)
            }
        }
    }

    @Test
    fun retryFinalSessionReadOnTheOriginalJourneyAndKeepVerdictOnExhaustion() = runTest {
        for (failures in listOf(1, 3)) {
            val fixture = Fixture(Journey.VERIFIER, failedSessionReads = failures)
            val result = fixture.run()
            assertEquals(failures == 1, result.isAccepted(mode = full))
            assertEquals(minOf(3, failures + 1), fixture.sessionReads)
            assertEquals(1, fixture.delivered)
            assertEquals(1, fixture.created)
            val attempt = fixture.attempts.single()
            assertEquals("test-1", attempt.testId)
            assertEquals(attempt.testId, result.conformanceTestId)
            assertEquals("PASSED", attempt.suiteResult)
            assertEquals(if (failures == 1) "COMPLETED" else "ERROR", attempt.outcome)
            assertFalse("CANARY" in result.errorMessage.orEmpty())
        }
    }

    @Test
    fun anUnusedSessionAndGatewayLogCannotProveNonDeliveryAfterDispatch() = runTest {
        val fixture = Fixture(Journey.VERIFIER, verifierStatus = Verification2Session.VerificationSessionStatus.UNUSED)
        assertFalse(fixture.run().isAccepted(mode = full))
        assertEquals(1, fixture.created)
        assertEquals(1, fixture.delivered)
        assertEquals("UNUSED", fixture.attempts.single().verifierStatus)
    }

    @Test
    fun cancellationIsDurableAndPropagates() = runTest {
        for (journey in Journey.entries) {
            val fixture = Fixture(journey, cancelOnDelivery = true)
            assertFailsWith<CancellationException> { fixture.run() }
            assertEquals(1, fixture.created)
            assertEquals(1, fixture.delivered)
            assertEquals(Attempt(1, "test-1", true, "CANCELLED",
                expectedWalletStatus = journey.expected.walletStatus), fixture.attempts.single())
        }
    }

    @Test
    fun cancellationDuringSessionReadKeepsTheSuiteVerdict() = runTest {
        val fixture = Fixture(Journey.VERIFIER, cancelSessionRead = true)
        assertFailsWith<CancellationException> { fixture.run() }
        assertEquals(Attempt(1, "test-1", true, "CANCELLED", "FINISHED", "PASSED"), fixture.attempts.single())
    }

    @Test
    fun invalidAttemptsOrRepeatedIdsCannotHideBehindOneAcceptedCase() = runTest {
        val fixture = Fixture(Journey.VERIFIER, preDispatchInterruptions = 1)
        val finalId = fixture.run().conformanceTestId
        val (first, last) = fixture.attempts
        fun reject(rows: List<Attempt>, seen: MutableSet<String> = mutableSetOf(finalId)) {
            Files.writeString(fixture.file, Json.encodeToString(rows))
            assertFailsWith<IllegalStateException> {
                FullPlanAttempts.requireComplete(fixture.dir.toString(), "plan", 0, finalId, seen, setOf("test-1", finalId),
                    Journey.VERIFIER.expected)
            }
        }
        reject(listOf(first.copy(testId = finalId), last))
        reject(listOf(first, last), mutableSetOf(finalId, "test-1"))
        reject(listOf(first.copy(dispatchStarted = true), last))
        reject(listOf(first.copy(verifierStatus = "SUCCESSFUL"), last))
        reject(listOf(first.copy(confirmedVerifierRejection = "WRONG_VCT"), last))
        reject(listOf(first, last.copy(testId = "other")))
        reject(listOf(first, first, last))
        reject(listOf(last))
        reject(emptyList())
    }

    @Test
    fun ordinaryCiPreservesItsExistingRetryAndWritesNoAttemptFiles() = runTest {
        val fixture = Fixture(Journey.VP_WALLET, resetOnDelivery = true)
        fixture.run(ConformanceExecutionMode.CI)
        assertEquals(2, fixture.created)
        assertFalse(Files.exists(fixture.file))
    }
}
