package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.testplans.http.ConformanceEvidenceRequired
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ConformanceCompletionTest {
    @Test
    fun completionWaitsThroughRunningAndContinuesCheckingEvidence() = runTest {
        var polls = 0
        var evidenceChecks = 0
        val statuses = listOf("WAITING", "RUNNING", "WAITING", "RUNNING", "FINISHED")
        HttpClient(MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/api/info/test" -> info(statuses[polls++])
                "/api/log/test" -> { evidenceChecks++; "[]" }
                else -> error("Unexpected request: ${request.url}")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json() } }.use { client ->
            ConformanceInterface("suite.example", 443, client).use { suite ->
                suite.waitForTestStatus("test", shouldBeWaiting = false, fulfillImagePlaceholders = true)
            }
        }
        assertEquals(5, polls)
        assertEquals(2, evidenceChecks)
    }

    @Test
    fun runningDoesNotBypassTheCompletionBudget() = runTest {
        HttpClient(MockEngine { respond(info("RUNNING"), headers = headersOf(HttpHeaders.ContentType, "application/json")) }) {
            install(ContentNegotiation) { json() }
        }.use { client ->
            ConformanceInterface("suite.example", 443, client).use { suite ->
                assertFailsWith<IllegalStateException> {
                    suite.waitForTestStatus("test", shouldBeWaiting = false, maxAttempts = 2)
                }
            }
        }
    }

    @Test
    fun interruptedIsTerminal() = runTest {
        var polls = 0
        HttpClient(MockEngine { polls++; respond(info("INTERRUPTED"), headers = headersOf(HttpHeaders.ContentType, "application/json")) }) {
            install(ContentNegotiation) { json() }
        }.use { client ->
            ConformanceInterface("suite.example", 443, client).use { it.waitForTestStatus("test", shouldBeWaiting = false) }
        }
        assertEquals(1, polls)
    }

    private val waiting = info("WAITING")
    private val passed = info("FINISHED", "PASSED")
    private val prompt = """[{"result":"REVIEW","upload":"screen"}]"""

    @Test
    fun temporaryPromptLeavesTerminalPassAndProtocolErrorAvailableToTheRunner() = runTest {
        val finalLog = """[
            {"result":"REVIEW","image_no_longer_required":true},
            {"src":"ExtractAuthorizationEndpointResponse","result":"SUCCESS","error":"invalid_request"}
        ]"""
        withSuite(listOf(waiting, passed, passed), listOf(prompt, finalLog)) {
            awaitCompletion()
            val terminal = getTestRunInfo("test")
            assertEquals("FINISHED", terminal.status)
            assertEquals("PASSED", terminal.result)
            val log = getTestLog("test")
            assertFalse(log.first().isPendingUpload)
            assertEquals("invalid_request", log.last().error?.jsonPrimitive?.content)
            assertNull(log.last().vpToken)
        }
    }

    @Test
    fun completionDuringTheSecondLogReadWinsOverAnOutdatedPrompt() = runTest {
        withSuite(listOf(waiting, waiting, passed), listOf(prompt, prompt)) {
            awaitCompletion()
        }
    }

    @Test
    fun retiredOrReplacedPromptsDoNotBlockWhileWaiting() = runTest {
        val changed = """[
            {"result":"REVIEW","upload":"screen","image_no_longer_required":true},
            {"result":"REVIEW","upload":"other"}
        ]"""
        withSuite(listOf(waiting, waiting, waiting, passed), listOf(prompt, changed)) {
            awaitCompletion()
        }
    }

    @Test
    fun runningAfterAPromptResumesPolling() = runTest {
        withSuite(listOf(waiting, info("RUNNING"), passed), listOf(prompt)) {
            awaitCompletion()
        }
    }

    @Test
    fun persistentPromptBlocksUsingTheLatestWaitingResult() = runTest {
        withSuite(listOf(waiting, waiting, info("WAITING", "WARNING")), listOf(prompt, prompt)) {
            val blocked = assertFailsWith<ConformanceEvidenceRequired> { awaitCompletion() }
            assertEquals("test", blocked.testId)
            assertEquals("WAITING", blocked.suiteStatus)
            assertEquals("WARNING", blocked.suiteResult)
        }
    }

    @Test
    fun interruptionAndTerminalReviewRemainSuiteOutcomes() = runTest {
        for ((status, result) in listOf("INTERRUPTED" to "FAILED", "FINISHED" to "REVIEW")) {
            val terminal = info(status, result)
            withSuite(listOf(waiting, terminal, terminal), listOf(prompt)) {
                awaitCompletion()
                val latest = getTestRunInfo("test")
                assertEquals(status, latest.status)
                assertEquals(result, latest.result)
            }
        }
    }

    @Test
    fun terminalStatusOnTheLastReadIsNotATimeout() = runTest {
        withSuite(listOf(waiting, passed), listOf("[]")) {
            awaitCompletion(maxAttempts = 0)
        }
    }

    private suspend fun ConformanceInterface.awaitCompletion(maxAttempts: Int = 3) =
        waitForTestStatus("test", shouldBeWaiting = false, fulfillImagePlaceholders = true,
            maxAttempts = maxAttempts, mode = ConformanceExecutionMode.FULL_PLAN)

    private suspend fun withSuite(
        statuses: List<String>,
        logs: List<String>,
        check: suspend ConformanceInterface.() -> Unit,
    ) {
        var polls = 0
        var logReads = 0
        val client = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method, "Full-plan polling must not upload or cancel")
            val body = when (request.url.encodedPath) {
                "/api/info/test" -> statuses[polls++]
                "/api/log/test" -> logs[logReads++]
                else -> error("Unexpected suite request")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json() } }
        ConformanceInterface("suite.example", 443, client).use { it.check() }
        assertEquals(statuses.size, polls)
        assertEquals(logs.size, logReads)
    }

    private fun info(status: String, result: String? = null) = """{
        "_id":"test","testId":"test","testName":"module","variant":{},
        "started":"2026-11-27T00:00:00Z","config":{},"owner":{"iss":"local","sub":"test"},
        "planId":"plan","status":"$status","result":${result?.let { "\"$it\"" }},"version":"5.3.4"
    }"""
}
