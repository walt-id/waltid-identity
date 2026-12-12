package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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

    private fun info(status: String) = """{
        "_id":"test","testId":"test","testName":"module","variant":{},
        "started":"2026-11-27T00:00:00Z","config":{},"owner":{"iss":"local","sub":"test"},
        "planId":"plan","status":"$status","result":null,"version":"5.3.4"
    }"""
}
