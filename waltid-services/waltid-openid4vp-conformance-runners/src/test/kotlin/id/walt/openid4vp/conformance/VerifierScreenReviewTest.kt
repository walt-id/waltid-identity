package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.runner.VerifierScreenReview
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import kotlin.test.*

class VerifierScreenReviewTest {
    private val prompt = TestLogEntry(id = "entry", testId = "test", src = "ExpectVerifierSuccessfulVerificationPage",
        result = "REVIEW", upload = "pending")
    // Digest comparison only. No browser, image generation or upload in this test.
    private val attached = prompt.copy(upload = null, img = "data:image/png;base64,YWJj")
    private val digest = MessageDigest.getInstance("SHA-256").digest("abc".toByteArray()).toHexString()

    @Test
    fun requiresExplicitBoundedLocalConfiguration() {
        val wait = "CONFORMANCE_VERIFIER_SCREEN_WAIT_SECONDS"
        val token = "CONFORMANCE_VERIFIER_SCREEN_TOKEN"
        val env = mapOf(wait to "45", token to "0".repeat(64))
        assertNotNull(VerifierScreenReview.local("localhost", 8443, env))
        assertNull(VerifierScreenReview.local("localhost", 8443, emptyMap()))
        assertNull(VerifierScreenReview.local("localhost", 8443, env - token))
        assertNull(VerifierScreenReview.local("suite.example", 8443, env))
        assertNull(VerifierScreenReview.local("localhost", 443, env))
        for (invalid in listOf("0", "-1", "91", "bad")) {
            assertNull(VerifierScreenReview.local("localhost", 8443, env + (wait to invalid)))
        }
    }

    @Test
    fun terminalReviewStaysReviewAndCannotPassAFullPlan() = runBlocking {
        val observed = assertNotNull(run())
        assertTrue(observed.matched)
        assertEquals("FINISHED", observed.info.status)
        assertEquals("REVIEW", observed.info.result)
        assertFalse(TestPlanResult(conformanceTestId = "test", conformanceStatus = observed.info.status,
            conformanceResult = observed.info.result).isAccepted(mode = ConformanceExecutionMode.FULL_PLAN))
    }

    @Test
    fun staleOrUnrelatedAttachmentsCannotResolveThePrompt() = runBlocking {
        for (log in listOf(listOf(prompt), listOf(attached, attached), listOf(attached.copy(testId = "other")),
            listOf(attached.copy(id = "different")), listOf(attached.copy(img = "data:image/png;base64,Yg==")),
            listOf(attached.copy(imageNoLongerRequired = true)))) {
            assertFalse(assertNotNull(run(log = log)).matched)
        }
        assertFalse(assertNotNull(run(sameSession = false)).matched)
        assertNull(run(pending = prompt.copy(src = "AnotherPrompt")))
        assertNull(run(pending = prompt.copy(testId = "other")))
    }

    @Test
    fun interruptionAndTimeoutCannotPassAndCancellationPropagates() = runBlocking {
        assertFalse(assertNotNull(run(status = "INTERRUPTED")).matched)
        assertNull(run(status = "WAITING"))
        assertFailsWith<CancellationException> { run(cancel = true) }
        Unit
    }

    private suspend fun run(
        log: List<TestLogEntry> = listOf(attached),
        pending: TestLogEntry = prompt,
        status: String = "FINISHED",
        sameSession: Boolean = true,
        cancel: Boolean = false,
    ): VerifierScreenReview.Outcome? {
        val operator = VerifierScreenReview(1) { binding ->
            if (cancel) throw CancellationException()
            assertEquals("test\nmodule\nsession\npresentation\npid\nentry\npending", binding)
            digest
        }
        val client = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            val body = when (request.url.encodedPath) {
                "/api/info/test" -> """{"_id":"test","testId":"test","testName":"module","variant":{},
                    "started":"2026-11-27T00:00:00Z","config":{},"owner":{"iss":"local","sub":"test"},
                    "planId":"plan","status":"$status","result":"REVIEW","version":"5.3.4"}"""
                "/api/log/test" -> Json.encodeToString(log)
                else -> error("Unexpected suite request")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json() } }
        return ConformanceInterface("localhost", 8443, client).use {
            operator.await(it, "module", pending, "test", "session", "presentation", "pid") { sameSession }
        }
    }
}
