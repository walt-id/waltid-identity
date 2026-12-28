package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.plans.vci.issuer.IssuerVariantModuleRunResult
import id.walt.openid4vp.conformance.testplans.runner.IssuerBrowserFailure
import id.walt.openid4vp.conformance.testplans.runner.IssuerBrowserTimeout
import id.walt.openid4vp.conformance.testplans.runner.IssuerModuleAttempt
import id.walt.openid4vp.conformance.testplans.runner.runIssuerModuleWithRetry
import id.walt.openid4vp.conformance.utils.JsonUtils.lenientJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Instant

class IssuerModuleRetryTest {
    private val waiting = IssuerVariantModuleRunResult("happy-flow", testId = "first", status = "WAITING")
    private val gateway = IssuerBrowserFailure("private details", "GET authorization -> HTTP 502", true)
    private val interrupted = waiting.copy(status = "INTERRUPTED")

    private val passed = waiting.copy(testId = "fresh", status = "FINISHED", accepted = true, result = "PASSED")
    private val info = TestRunInfo(
        "first", "first", "happy-flow", JsonObject(emptyMap()), Instant.fromEpochMilliseconds(0), JsonObject(emptyMap()),
        owner = TestRunInfo.Owner("issuer", "operator"), planId = "plan", status = "WAITING", result = null, version = "5.2.4",
    )
    private val stopped = TestLogEntry(
        src = "happy-flow", result = "INTERRUPTED",
        msg = "Test was interrupted before it could complete. The test was requested to stop via the conformance suite API.",
    )
    private val noPoll: suspend (String) -> TestRunInfo = { fail("Unexpected status check") }

    @Test
    fun cancelsBeforeReplacingAndKeepsFirstEvidenceSeparateFromVerdict() = runTest {
        val actions = mutableListOf<String>()
        val states = ArrayDeque(listOf("WAITING", "WAITING", "INTERRUPTED", "INTERRUPTED"))
        val result = runIssuerModuleWithRetry(
            readLog = { actions += "log"; if (states.isEmpty()) listOf(stopped) else emptyList() },
            cancelWaiting = { actions += "cancel $it"; true },
            readInfo = { info.copy(status = states.removeFirst().also { actions += it }) },
        ) {
            if (actions.isEmpty()) {
                actions += "create"
                IssuerModuleAttempt(waiting, gateway)
            } else {
                actions += "replace"
                IssuerModuleAttempt(passed)
            }
        }
        assertEquals(
            listOf("create", "log", "WAITING", "cancel first", "WAITING", "INTERRUPTED", "log", "INTERRUPTED", "log", "replace"),
            actions,
        )
        assertEquals(passed.copy(
            retrySummary = "WAITING before login. GET authorization -> HTTP 502",
            firstTestId = "first", firstStatus = "INTERRUPTED",
        ), result)
    }

    @Test
    fun acknowledgedCancellationCannotHideLateVerdictsOrFailedAssertions() = runTest {
        val halted = info.copy(status = "INTERRUPTED")
        for ((last, log) in listOf(
            info to emptyList(),
            halted to listOf(stopped.copy(msg = "Stopping test due to alias conflict")),
            halted to listOf(stopped, TestLogEntry(result = "FAILURE")),
            halted.copy(result = "FAILED") to listOf(stopped),
            info.copy(status = "FINISHED", result = "FAILED") to listOf(stopped),
        )) {
            var cancelled = false
            var calls = 0
            val result = runIssuerModuleWithRetry(
                readLog = { if (cancelled) log else emptyList() },
                cancelWaiting = { cancelled = true; true },
                readInfo = { if (cancelled) last else info },
            ) {
                calls++
                IssuerModuleAttempt(waiting, gateway)
            }
            assertEquals(1, calls)
            assertEquals(waiting.copy(status = last.status, result = last.result), result)
        }
    }

    @Test
    fun usesThePinnedSuiteCredentialStatusShapeWithoutIgnoringOtherFailures() = runTest {
        val log = lenientJson.decodeFromString<List<TestLogEntry>>(
            """[{"response_status_code":"502 BAD_GATEWAY"},
                {"src":"EnsureHttpStatusCodeIsAnyOf","result":"FAILURE","http_status":502,"expected_status_codes":[200,202]}]""",
        )
        for ((events, expected) in listOf(
            log to "PASSED",
            log.take(1) to "PASSED",
            log.takeLast(1) to "PASSED",
            (log + log.last().copy(src = "OtherAssertion")) to "FAILED",
            listOf(TestLogEntry(responseStatusCode = JsonPrimitive("502 unrelated"))) to "FAILED",
        )) {
            var calls = 0
            val result = runIssuerModuleWithRetry({ events }, { fail("Already interrupted") }, noPoll) {
                IssuerModuleAttempt(if (++calls == 1) interrupted.copy(result = "FAILED") else passed)
            }
            assertEquals(expected, result.result)
        }
    }

    @Test
    fun gatewayAndBrowserFailuresShareOneAttemptBudget() = runTest {
        var calls = 0
        val result = runIssuerModuleWithRetry(
            readLog = { listOf(TestLogEntry(responseStatusCode = JsonPrimitive(503))) },
            cancelWaiting = { fail("Already interrupted") },
            readInfo = noPoll,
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
        for (original in listOf("FAILED", "UNKNOWN")) {
            val first = interrupted.copy(result = original)
            var calls = 0
            val result = runIssuerModuleWithRetry(
                readLog = { listOf(TestLogEntry(result = "FAILURE", actual = JsonPrimitive(502))) },
                cancelWaiting = { fail("Already interrupted") },
                readInfo = noPoll,
            ) {
                IssuerModuleAttempt(if (++calls == 1) first else passed)
            }
            assertEquals(2, calls)
            assertEquals(passed.copy(
                retrySummary = "Suite INTERRUPTED with result $original after a gateway response",
                firstTestId = "first", firstStatus = "INTERRUPTED", firstResult = original,
            ), result)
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
        val result = runIssuerModuleWithRetry({ log }, { fail("Already interrupted") }, noPoll) {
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
            val result = runIssuerModuleWithRetry({ fail("Unexpected log read") }, { fail("Unexpected cancellation") }, noPoll) {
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
        assertSame(waiting, runIssuerModuleWithRetry({ listOf(assertion) }, cancel, { info }) { attempt() })
        assertSame(waiting, runIssuerModuleWithRetry({ error("Unavailable") }, cancel, { info }) { attempt() })
        assertSame(waiting, runIssuerModuleWithRetry({ emptyList() }, cancel, { info }) { attempt() })
        assertEquals(1, cancellations)
        assertEquals(3, calls)
    }

    @Test
    fun cancellationStopsRecovery() = runTest {
        var calls = 0
        assertFailsWith<CancellationException> {
            runIssuerModuleWithRetry({ emptyList() }, { throw CancellationException() }, { info }) {
                calls++
                IssuerModuleAttempt(waiting, gateway)
            }
        }
        assertEquals(1, calls)
    }
}
