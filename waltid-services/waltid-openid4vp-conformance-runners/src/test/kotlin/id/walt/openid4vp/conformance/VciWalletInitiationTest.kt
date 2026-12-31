package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.adapter.INVOCATION_HEADER
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.FullPlanAttempts
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module
import id.walt.openid4vp.conformance.testplans.plans.vci.wallet.VciWalletTestPlan
import id.walt.openid4vp.conformance.testplans.runner.VciWalletTestPlanRunner
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VciWalletInitiationTest {
    @TempDir lateinit var root: Path

    private val formats = listOf("sd_jwt_vc", "mdoc")
    private val issuance = "oid4vci-1_0-wallet-test-credential-issuance"
    private val fapi = "fapi2-security-profile-final-client-test-"
    private val discovery = fapi + "discovery-issuer-mismatch"
    private val callbackRejections = listOf(
        "invalid-authorization-response-iss",
        "remove-authorization-response-iss",
        "ensure-authorization-response-with-invalid-state-fails",
        "ensure-authorization-response-with-invalid-missing-state-fails",
    ).map { fapi + it }
    private val issuer = "https://suite.example/issuer/"
    private val endpoint = "http://wallet.example/credential-offer?"
    private val reference = "${issuer}credential_offer/example?hint=one%2Ftwo&lang=en"
    private val inline = """{"credential_issuer":"$issuer","credential_configuration_ids":["identity"],
        "grants":{"authorization_code":{"issuer_state":"CANARY"}}}""".trimIndent()
    private val valueQuery = "credential_offer=${inline.encodeURLParameter()}"
    private val referenceQuery = "credential_offer_uri=${reference.encodeURLParameter()}"
    private val offers = mapOf("by_value" to valueQuery, "by_reference" to referenceQuery)

    @Test
    fun issuerInitiationWaitsForTheSelectedOfferAndPreservesItOnBothDrivers() = runTest {
        for (format in formats) for ((delivery, query) in offers) {
            val url = endpoint + query
            val rest = assertNotNull(exercise(format, issuance, delivery, listOf(url), delayed = true))
            assertEquals("/credential-offer", rest.encodedPath)
            val parameter = query.substringBefore('=')
            assertEquals(setOf(parameter, "grant_type", "batch"), rest.parameters.names())
            assertEquals(if (delivery == "by_value") inline else reference, rest.parameters[parameter])

            for (module in listOf(fapi + "happy-path", discovery) + callbackRejections) {
                val sdk = assertNotNull(exercise(format, module, delivery, listOf(url), delayed = true))
                assertEquals("/issuance-session", sdk.encodedPath)
                assertEquals(setOf("offer_url", "format", "batch"), sdk.parameters.names())
                assertEquals(url, sdk.parameters["offer_url"])
                assertEquals(format, sdk.parameters["format"])
            }
        }
    }

    @Test
    fun missingSwappedEmptyDuplicateAndAmbiguousOffersNeverReachTheWallet() = runTest {
        for (format in formats) for ((delivery, query) in offers) for (module in listOf(issuance, discovery)) {
            val swapped = if (delivery == "by_value") referenceQuery else valueQuery
            val name = query.substringBefore('=')
            for (urls in listOf(
                emptyList(),
                listOf(endpoint + "other=CANARY"),
                listOf(endpoint + swapped),
                listOf(endpoint + name + "=%20"),
                listOf(endpoint + name + "=" + swapped.substringAfter('=')),
                listOf(endpoint + query + "&" + query),
                listOf(endpoint + query + "&" + query.replaceFirst("c", "%63")),
                listOf(endpoint + query + "&" + name),
                listOf(endpoint + query + "&" + swapped),
                listOf(endpoint + query + "&" + swapped.substringBefore('=')),
                listOf(endpoint + query, endpoint + query),
            )) {
                exercise(format, module, delivery, urls, reject = true)
            }
            exercise(format, module, delivery, listOf(endpoint + query), mirror = endpoint + swapped, reject = true)
        }
    }

    @Test
    fun walletInitiationUsesTheIssuerAloneAndRejectsAnUnexpectedOffer() = runTest {
        for (format in formats) for (module in listOf(issuance, discovery)) {
            val request = assertNotNull(exercise(format, module, "by_value", emptyList(), walletInitiated = true))
            assertEquals("/issuance-session", request.encodedPath)
            assertEquals(setOf("credential_issuer", "format", "batch"), request.parameters.names())
            assertEquals(issuer, request.parameters["credential_issuer"])
            assertEquals(format, request.parameters["format"])
            for (offer in offers.values) {
                exercise(format, module, "by_value", listOf(endpoint + offer), walletInitiated = true, reject = true)
            }
            exercise(format, module, "by_value", emptyList(), walletInitiated = true, exposedIssuer = "", reject = true)
        }
    }

    @Test
    fun suitePassCannotCreditReadinessOrAReceiptFromAnotherAttempt() = runTest {
        for (invalidReceipt in listOf(
            "Credential offer endpoint ready",
            """{"status":"STORED"}""",
            """{"type":"stored","invocationId":"CANARY-old","count":2}""",
        )) {
            exercise("sd_jwt_vc", issuance, "by_value", listOf(endpoint + valueQuery), invalidReceipt = invalidReceipt)
        }
    }

    @Test
    fun ordinaryPreAuthorizationCanReceiveAnOfferWithoutWaitingForAStatusTransition() = runTest {
        val preAuth = """{"credential_issuer":"$issuer","credential_configuration_ids":["identity"],
            "grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"CANARY"}}}"""
        val link = "openid-credential-offer://?credential_offer=${preAuth.encodeURLParameter()}"
        val request = assertNotNull(exercise(
            "sd_jwt_vc", issuance, "by_value", listOf(link), preAuth = true, exposedIssuer = ""))
        assertEquals("/credential-offer", request.encodedPath)
        assertEquals(preAuth, request.parameters["credential_offer"])
        assertEquals("pre_authorization_code", request.parameters["grant_type"])
    }

    @Test
    fun explicitDeferredRestModulesRequestWalletContinuations() = runTest {
        val link = endpoint + valueQuery
        for (requestMode in listOf("immediate", "deferred")) {
            val request = assertNotNull(exercise(
                "sd_jwt_vc", issuance, "by_value", listOf(link), issuanceMode = requestMode,
            ))
            assertEquals("/credential-offer", request.encodedPath)
            assertEquals("true".takeIf { requestMode == "deferred" }, request.parameters["deferred"])
        }
    }

    private suspend fun exercise(
        format: String,
        module: String,
        delivery: String,
        urls: List<String>,
        walletInitiated: Boolean = false,
        delayed: Boolean = false,
        preAuth: Boolean = false,
        exposedIssuer: String = issuer,
        mirror: String? = null,
        reject: Boolean = false,
        invalidReceipt: String? = null,
        issuanceMode: String? = null,
    ): Url? {
        val variant = JsonObject(issuanceMode?.let {
            mapOf("vci_credential_issuance_mode" to JsonPrimitive(it))
        }.orEmpty())
        val plan = object : VciWalletTestPlan {
            override val description = "VCI"
            override val configuration = JsonObject(emptyMap())
            override val variant = mapOf(
                "credential_format" to format,
                "vci_authorization_code_flow_variant" to if (walletInitiated) "wallet_initiated" else "issuer_initiated",
                "vci_credential_offer_variant" to delivery,
                "vci_grant_type" to if (preAuth) "pre_authorization_code" else "authorization_code",
            )
        }
        val mode = if (preAuth || issuanceMode != null) ConformanceExecutionMode.CI else ConformanceExecutionMode.FULL_PLAN
        val dir = Files.createTempDirectory(root, "handoff-")
        val dispatched = mutableListOf<Url>()
        var reads = 0
        var cancelled = false
        val time = "2026-01-01T00:00:00Z"
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/api/runner" -> """{"id":"test","name":"$module","url":"https://suite.example/test"}"""
                "/api/info/test" -> {
                    val status = when {
                        dispatched.isNotEmpty() -> "FINISHED"
                        preAuth -> "RUNNING"
                        else -> "WAITING"
                    }
                    """{"_id":"test","testId":"test","testName":"$module","variant":{},"started":"$time",
                        "config":{},"owner":{"iss":"local","sub":"test"},"planId":"plan",
                        "status":"$status","result":"PASSED","version":"test"}"""
                }
                "/api/runner/test" -> if (request.method == HttpMethod.Delete) {
                    cancelled = true
                    "{}"
                } else {
                    reads++
                    val published = if (delayed && reads == 1) emptyList() else urls
                    val mirrors = published.map { mapOf("url" to (mirror ?: it), "method" to "GET") }
                    """{"id":"test","name":"$module","created":"$time","updated":"$time",
                        "owner":{"iss":"local","sub":"test"},"browser":{"show_qr_code":true,
                        "urls":${Json.encodeToString(published)},"urlsWithMethod":${Json.encodeToString(mirrors)}},
                        "exposed":{"credential_issuer":"$exposedIssuer"}}"""
                }
                "/issuance-session", "/credential-offer" -> {
                    dispatched.add(request.url)
                    val error = when (module) {
                        discovery -> "ISSUER_METADATA"
                        in callbackRejections -> "INVALID_CALLBACK"
                        else -> null
                    }
                    if (error != null) return@MockEngine respond(
                        """{"type":"rejected","invocationId":"${request.headers[INVOCATION_HEADER]}","code":"$error"}""", HttpStatusCode.BadRequest, headers)
                    invalidReceipt ?: request.storedReceipt()
                }
                else -> error("Unexpected request")
            }
            respond(body, headers = headers)
        }
        val result = HttpClient(engine) { install(ContentNegotiation) { json() } }.use { client ->
            VciWalletTestPlanRunner(plan, "suite.example", 443, client,
                conformance = ConformanceInterface("suite.example", 443, client), reportRoot = dir.toString(),
            ).runModule("plan", 0, Module(module, variant = variant), mode)
        }
        assertEquals(!reject && invalidReceipt == null, result.isAccepted(mode = mode), "$format / $module / $delivery")
        assertFalse("CANARY" in result.errorMessage.orEmpty())
        assertEquals(reject, cancelled)
        if (mode == ConformanceExecutionMode.FULL_PLAN) {
            val history = Files.readString(dir.resolve("attempts/plan/0.json"))
            assertFalse("CANARY" in history)
            val attempt = Json.decodeFromString<List<FullPlanAttempts.Attempt>>(history).single()
            assertEquals(!reject, attempt.dispatchStarted)
            if (invalidReceipt != null) {
                assertEquals("PASSED", attempt.suiteResult)
                assertEquals("ERROR", attempt.walletStatus)
            }
        }
        if (reject) {
            assertTrue(dispatched.isEmpty())
            return null
        }
        assertEquals(if (delayed) 2 else 1, reads)
        return dispatched.single()
    }
}
