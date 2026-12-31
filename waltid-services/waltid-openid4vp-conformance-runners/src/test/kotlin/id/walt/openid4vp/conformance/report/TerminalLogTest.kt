package id.walt.openid4vp.conformance.report

import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalLogTest {
    private val id = "test-1"
    private val module = "oid4vp-1final-verifier-happy-flow"
    private val startup = TestLogEntry(testId = id, src = module, msg = "Setup Done")
    private val marker = startup.copy(msg = null, result = "FINISHED", testModuleResult = "PASSED")

    private fun summary(vararg rows: TestLogEntry) = TerminalLog.summarize(id, rows.toList())
    private fun TerminalLog.matchesPass() = matchesTerminal(id, module, "FINISHED", "PASSED")

    @Test
    fun suiteCompletionSurvivesRoundTripWithEarlierReviewAndSubsequentCleanup() {
        val rows = Json.decodeFromString<List<TestLogEntry>>("""[
            {"testId":"$id","src":"ExpectRedirectUriErrorPage","result":"REVIEW"},
            {"testId":"$id","src":"$module","result":"FINISHED","testmodule_result":"PASSED"},
            {"testId":"$id","src":"$module","msg":"private-canary"}
        ]""")
        val encoded = Json.encodeToString(TerminalLog.summarize(id, rows))
        assertFalse("private-canary" in encoded || module in encoded)
        val log = Json.decodeFromString<TerminalLog>(encoded)
        assertTrue(log.matchesPass())
        assertEquals(3, log.entries)
        assertEquals(mapOf("REVIEW" to 1), log.conditions["ExpectRedirectUriErrorPage"])
        assertEquals(mapOf("FINISHED" to 1, "OTHER" to 1), log.conditions["OTHER"])
    }

    @Test
    fun startupMissingAndDuplicatedMarkersCannotEstablishCompletion() {
        assertFalse(summary(startup).matchesPass())
        assertFalse(summary(startup.copy(testModuleResult = "PASSED")).matchesPass())
        assertFalse(summary(marker.copy(testModuleResult = null)).matchesPass())
        assertFalse(summary(marker, marker).matchesPass())
        assertFalse(summary(marker, marker.copy(testModuleResult = "FAILED")).matchesPass())
        assertFalse(summary(marker.copy(result = "INTERRUPTED"), marker).matchesPass())
    }

    @Test
    fun markerMustBelongToTheSameTestIdAndExactModule() {
        assertFalse(summary(startup, marker.copy(testId = "other")).matchesPass())
        assertFalse(summary(marker).matchesTerminal("other", module, "FINISHED", "PASSED"))
        assertFalse(summary(marker.copy(src = null)).matchesPass())
        assertFalse(summary(marker.copy(src = "other.$module")).matchesPass())
        assertFalse(summary(marker).matchesTerminal(id, "other-module", "FINISHED", "PASSED"))
    }

    @Test
    fun markerVerdictMustAgreeWithSuiteEvenForNonPassingTests() {
        for (verdict in listOf("FAILED", "REVIEW", "WARNING", "SKIPPED")) {
            val log = summary(marker.copy(testModuleResult = verdict))
            assertTrue(log.matchesTerminal(id, module, "FINISHED", verdict))
            assertFalse(log.matchesPass())
            assertFalse(summary(marker).matchesTerminal(id, module, "FINISHED", verdict))
        }
        assertFalse(summary(marker).matchesTerminal(id, module, "FINISHED", null))
        assertFalse(summary(marker).matchesTerminal(id, module, "WAITING", "PASSED"))
    }

    @Test
    fun arbitraryMarkerValuesAreNeitherPersistedNorAccepted() {
        val source = "private-canary".repeat(100)
        val result = "secret-canary"
        val log = summary(marker.copy(src = source, testModuleResult = result))
        assertFalse("canary" in Json.encodeToString(log))
        assertFalse(log.matchesTerminal(id, source, "FINISHED", result))
        assertFalse(summary(marker.copy(testModuleResult = result)).matchesTerminal(id, module, "FINISHED", result))
        assertFalse(summary(marker.copy(src = source)).matchesTerminal(id, source, "FINISHED", "PASSED"))
    }

    @Test
    fun interruptedAttemptsNeedAnOwnedLogButCanLackAMarker() {
        fun TerminalLog.matchesInterruption() = matchesTerminal(id, module, "INTERRUPTED", null)
        assertTrue(summary(startup).matchesInterruption())
        assertTrue(summary(startup.copy(result = "INTERRUPTED")).matchesInterruption())
        assertFalse(summary().matchesInterruption())
        assertFalse(summary(startup.copy(testId = "other")).matchesInterruption())
        assertFalse(summary(marker).matchesInterruption())
    }

    @Test
    fun persistedMarkerFieldsCannotOverrideMissingOrDuplicateCounts() {
        val log = summary(marker)
        assertFalse(log.copy(conditions = mapOf("OTHER" to mapOf("INFO" to 1))).matchesPass())
        assertFalse(log.copy(entries = 2, conditions = mapOf("OTHER" to mapOf("FINISHED" to 2))).matchesPass())
        assertFalse(log.copy(sourceSha256 = null).matchesPass())
        assertFalse(log.copy(testModuleResult = "REVIEW").matchesPass())
    }
}
