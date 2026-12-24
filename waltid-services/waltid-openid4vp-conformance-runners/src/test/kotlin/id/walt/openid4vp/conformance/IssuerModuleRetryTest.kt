package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.plans.vci.issuer.IssuerVariantModuleRunResult
import id.walt.openid4vp.conformance.testplans.runner.IssuerBrowserFailure
import id.walt.openid4vp.conformance.testplans.runner.IssuerBrowserTimeout
import id.walt.openid4vp.conformance.testplans.runner.IssuerModuleAttempt
import id.walt.openid4vp.conformance.testplans.runner.runIssuerModuleWithRetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.fail

class IssuerModuleRetryTest {
    private val waiting = IssuerVariantModuleRunResult("happy-flow", testId = "first", status = "WAITING")
    private val gateway = IssuerBrowserFailure("private details", "GET authorization -> HTTP 502", true)
    private val interrupted = waiting.copy(status = "INTERRUPTED")

    @Test
    fun cancelsBeforeReplacingAndKeepsFirstEvidenceSeparateFromVerdict() = runTest {
        val actions = mutableListOf<String>()
        val passed = waiting.copy(testId = "fresh", status = "FINISHED", accepted = true, result = "PASSED")
        val result = runIssuerModuleWithRetry(
            readLog = { actions += "read $it"; emptyList() },
            cancelWaiting = { actions += "cancel $it"; true },
        ) {
            if (actions.isEmpty()) {
                actions += "create"
                IssuerModuleAttempt(waiting, gateway)
            } else {
                actions += "replace"
                IssuerModuleAttempt(passed)
            }
        }
        assertEquals(listOf("create", "read first", "cancel first", "replace"), actions)
        assertEquals(passed.copy(retrySummary = "WAITING before login. GET authorization -> HTTP 502"), result)
    }

    @Test
    fun gatewayAndBrowserFailuresShareOneAttemptBudget() = runTest {
        var calls = 0
        val result = runIssuerModuleWithRetry(
            readLog = { listOf(TestLogEntry(responseStatusCode = JsonPrimitive(503))) },
            cancelWaiting = { fail("Already interrupted") },
        ) {
            if (++calls == 1) IssuerModuleAttempt(interrupted)
            else IssuerModuleAttempt(waiting.copy(testId = "fresh", failureSummary = gateway.safeSummary), gateway)
        }
        assertEquals(2, calls)
        assertEquals(false, result.accepted)
        assertEquals(gateway.safeSummary, result.failureSummary)
        assertEquals("Suite interrupted after a gateway response", result.retrySummary)
    }

    @Test
    fun suiteGatewayInterruptionKeepsFirstResultWhenTheReplacementPasses() = runTest {
        val passed = waiting.copy(testId = "fresh", status = "FINISHED", result = "PASSED", accepted = true)
        for (original in listOf("FAILED", "UNKNOWN")) {
            val first = interrupted.copy(result = original)
            var calls = 0
            val result = runIssuerModuleWithRetry(
                readLog = { listOf(TestLogEntry(result = "FAILURE", actual = JsonPrimitive(502))) },
                cancelWaiting = { fail("Already interrupted") },
            ) {
                IssuerModuleAttempt(if (++calls == 1) first else passed)
            }
            assertEquals(2, calls)
            assertEquals(passed.copy(retrySummary = "Suite INTERRUPTED with result $original after a gateway response"), result)
        }
    }

    @Test
    fun gatewayElsewhereInTheLogDoesNotReplaceAFailedAssertion() = runTest {
        val log = listOf(
            TestLogEntry(responseStatusCode = JsonPrimitive(502)),
            TestLogEntry(result = "FAILURE", actual = JsonPrimitive(401)),
        )
        val failed = interrupted.copy(result = "FAILED")
        var calls = 0
        val result = runIssuerModuleWithRetry({ log }, { fail("Already interrupted") }) {
            calls++
            IssuerModuleAttempt(failed)
        }
        assertSame(failed, result)
        assertEquals(1, calls)
    }

    @Test
    fun neverRetriesAStallRejectionVerdictOrUnknownState() = runTest {
        for (first in listOf(
            IssuerModuleAttempt(waiting),
            IssuerModuleAttempt(waiting, IssuerBrowserTimeout("private", "timeout")),
            IssuerModuleAttempt(waiting, IssuerBrowserFailure("private", "callback rejected", false)),
            IssuerModuleAttempt(waiting.copy(status = null), gateway),
            IssuerModuleAttempt(waiting.copy(status = "FINISHED", result = "FAILED"), gateway),
            IssuerModuleAttempt(waiting.copy(status = "FINISHED", result = "FAILED")),
            IssuerModuleAttempt(interrupted.copy(result = "FAILED"), gateway),
            IssuerModuleAttempt(interrupted.copy(result = "REVIEW")),
            IssuerModuleAttempt(interrupted.copy(accepted = true, result = "SKIPPED")),
        )) {
            var calls = 0
            val result = runIssuerModuleWithRetry({ fail("Unexpected log read") }, { fail("Unexpected cancellation") }) {
                calls++
                first
            }
            assertSame(first.module, result)
            assertEquals(1, calls)
        }
    }

    @Test
    fun requiresCleanSuiteLogAndAcknowledgedCancellation() = runTest {
        var calls = 0
        var cancellations = 0
        val attempt = { calls++; IssuerModuleAttempt(waiting, gateway) }
        val cancel = { _: String -> cancellations++; false }
        val assertion = TestLogEntry(result = "FAILURE", actual = JsonPrimitive(400))
        assertSame(waiting, runIssuerModuleWithRetry({ listOf(assertion) }, cancel) { attempt() })
        assertSame(waiting, runIssuerModuleWithRetry({ error("Unavailable") }, cancel) { attempt() })
        assertSame(waiting, runIssuerModuleWithRetry({ emptyList() }, cancel) { attempt() })
        assertEquals(1, cancellations)
        assertEquals(3, calls)
    }

    @Test
    fun cancellationStopsRecovery() = runTest {
        var calls = 0
        assertFailsWith<CancellationException> {
            runIssuerModuleWithRetry({ emptyList() }, { throw CancellationException() }) {
                calls++
                IssuerModuleAttempt(waiting, gateway)
            }
        }
        assertEquals(1, calls)
    }
}
