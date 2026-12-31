package id.walt.openid4vp.conformance.report

import id.walt.openid4vp.conformance.testplans.consoleOutcome
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.http.SuiteReachedTerminalBeforeReady
import id.walt.openid4vp.conformance.testplans.http.safeConformanceFailure
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.runner.ConformanceTransportRetry
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** One history per offered position. A second attempt must never replace the first one's evidence. */
internal class FullPlanAttempts(
    planId: String,
    index: Int,
    reportRoot: String,
    private val expectedWalletStatus: String? = null,
) {
    @Serializable
    internal data class Attempt(
        val number: Int,
        val testId: String? = null,
        val dispatchStarted: Boolean = false,
        val outcome: String = "RUNNING",
        val suiteStatus: String? = null,
        val suiteResult: String? = null,
        val walletStatus: String? = null,
        val verifierStatus: String? = null,
        val expectedWalletStatus: String? = null,
        val confirmedVerifierRejection: String? = null,
    )

    private val file = path(reportRoot, planId, index)
    private val history = mutableListOf<Attempt>()
    private val current get() = history.last()

    private fun save(attempt: Attempt) {
        history[history.lastIndex] = attempt
        val pending = file.resolveSibling("${file.fileName}.tmp")
        Files.writeString(pending, json.encodeToString(history))
        Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING)
    }

    fun created(testId: String) {
        check(current.testId == null && testId.matches(Regex("[A-Za-z0-9_-]+")))
        save(current.copy(testId = testId))
        check(history.count { it.testId == testId } == 1) { "Suite reused a previous attempt ID" }
    }

    /** Persist before starting a side effect. A reset during the call leaves delivery ambiguous. */
    fun dispatch() {
        check(current.testId != null && !current.dispatchStarted)
        save(current.copy(dispatchStarted = true))
    }

    // Keep typed SDK failures even when the code is outside the progress log's allowlist.
    fun observedWallet(status: String) {
        val action = WalletIssuanceErrorCode.entries.firstOrNull { it.name == status }?.name ?: status.consoleOutcome()
        save(current.copy(walletStatus = action))
    }

    fun observedSuite(status: String, result: String?) =
        save(current.copy(suiteStatus = status.consoleOutcome(), suiteResult = result?.consoleOutcome()))

    suspend fun run(
        suite: ConformanceInterface,
        name: String,
        execute: suspend (FullPlanAttempts) -> TestPlanResult,
    ): TestPlanResult {
        Files.createDirectories(file.parent)
        Files.createFile(file)
        while (true) {
            history += Attempt(history.size + 1, expectedWalletStatus = expectedWalletStatus)
            save(current)
            try {
                val result = try {
                    execute(this)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SuiteReachedTerminalBeforeReady) {
                    check(e.testId == current.testId)
                    save(current.copy(outcome = "STOPPED_BEFORE_READY", suiteStatus = e.status.consoleOutcome(),
                        suiteResult = e.result?.consoleOutcome()))
                    if (current.number == 1 && !current.dispatchStarted && e.status == "INTERRUPTED" &&
                        gatewayInterrupted(suite, e)) {
                        save(current.copy(outcome = "GATEWAY_INTERRUPTION"))
                        continue
                    }
                    TestPlanResult(name, e.testId, e.status, e.result, errorMessage = "Suite stopped before handoff")
                } catch (e: Exception) {
                    val id = current.testId
                    val failure = e.safeConformanceFailure(if (id == null) "Create test" else "Run test")
                    TestPlanResult(name, id ?: "N/A", conformanceResult = "ERROR",
                        blockerReason = failure.takeIf { id == null }, errorMessage = failure.takeIf { id != null })
                }
                check((current.testId ?: "N/A") == result.conformanceTestId)
                val outcome = when {
                    result.conformanceStatus == "INTERRUPTED" -> "INTERRUPTED"
                    result.blockerReason != null || result.skipReason != null -> "BLOCKED"
                    result.errorMessage != null -> "ERROR"
                    else -> "COMPLETED"
                }
                save(current.copy(
                    outcome = outcome,
                    suiteStatus = result.conformanceStatus?.consoleOutcome() ?: current.suiteStatus,
                    suiteResult = if (result.conformanceStatus == null) current.suiteResult else result.conformanceResult?.consoleOutcome(),
                    walletStatus = current.walletStatus ?: result.walletStatus?.consoleOutcome(),
                    verifierStatus = result.verifierStatus?.name,
                    confirmedVerifierRejection = result.confirmedVerifierRejection,
                ))
                return result
            } catch (e: CancellationException) {
                save(current.copy(outcome = "CANCELLED"))
                throw e
            }
        }
    }

    private suspend fun gatewayInterrupted(suite: ConformanceInterface, e: SuiteReachedTerminalBeforeReady): Boolean =
        try {
            ConformanceTransportRetry.interruptedBeforeReadyByGateway(e, suite.getTestLog(e.testId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }

    companion object {
        private val json = Json { encodeDefaults = true; prettyPrint = true }

        private fun path(root: String, planId: String, index: Int): Path {
            require(planId.matches(Regex("[A-Za-z0-9_-]+")) && index >= 0)
            return Path.of(root, "attempts", planId, "$index.json")
        }

        /** The final ID was already reconciled with coverage. Earlier IDs must be unique too. */
        fun requireComplete(
            root: String, planId: String, index: Int, finalId: String, seen: MutableSet<String>,
            terminalIds: Set<String>, expected: HaipInventory.RequiredOutcome,
        ) {
            val file = path(root, planId, index)
            check(Files.isRegularFile(file)) { "Missing attempt history for $planId/$index" }
            val attempts = json.decodeFromString<List<Attempt>>(Files.readString(file))
            check(attempts.size in 1..2 && attempts.withIndex().all { (i, row) -> row.number == i + 1 })
            check(terminalIds == attempts.mapNotNull { it.testId }.toSet()) { "Attempt IDs differ from terminal evidence for $planId/$index" }
            for (row in attempts.dropLast(1)) {
                check(!row.dispatchStarted && row.outcome == "GATEWAY_INTERRUPTION" && row.suiteStatus == "INTERRUPTED" &&
                    row.walletStatus == null && row.verifierStatus == null && row.confirmedVerifierRejection == null &&
                    row.testId != null && seen.add(row.testId)) { "Invalid earlier attempt for $planId/$index" }
            }
            val last = attempts.last()
            check(attempts.all { it.expectedWalletStatus == expected.walletStatus } &&
                last.walletStatus == expected.walletStatus && last.verifierStatus == expected.verifierStatus &&
                last.confirmedVerifierRejection == expected.verifierRejection) {
                "Missing or inconsistent product observation for $planId/$index"
            }
            check(last.testId == finalId && last.dispatchStarted && last.outcome == "COMPLETED" &&
                last.suiteStatus == "FINISHED" && last.suiteResult == "PASSED") {
                "Missing or inconsistent final attempt for $planId/$index"
            }
        }
    }
}
