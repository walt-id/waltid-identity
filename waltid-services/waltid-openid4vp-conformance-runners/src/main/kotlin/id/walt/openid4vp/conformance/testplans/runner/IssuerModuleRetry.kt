package id.walt.openid4vp.conformance.testplans.runner

import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.plans.vci.issuer.IssuerVariantModuleRunResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal class IssuerModuleAttempt(
    val module: IssuerVariantModuleRunResult,
    val browserFailure: IssuerBrowserDiagnostic? = null,
)

/** One shared retry budget. Every attempt creates a new suite test and owns its offers and proof evidence. */
internal suspend fun runIssuerModuleWithRetry(
    readLog: suspend (String) -> List<TestLogEntry>,
    cancelWaiting: suspend (String) -> Boolean,
    readInfo: suspend (String) -> TestRunInfo,
    attempt: suspend () -> IssuerModuleAttempt,
): IssuerVariantModuleRunResult {
    val first = attempt()
    var module = first.module
    val id = module.testId?.takeIf { it.isNotBlank() } ?: return module
    if (module.accepted) return module

    val reason = try {
        val browser = first.browserFailure
        if (browser != null) {
            if (!browser.transientBeforeLogin || module.result != null ||
                module.status !in setOf("WAITING", "INTERRUPTED")
            ) return module
            if (readLog(id).any { it.blocksBrowserRetry() }) return module
            if (module.status == "WAITING") {
                val stopped = cancelAndConfirm(id, module.testModule, cancelWaiting, readLog) {
                    val latest = readInfo(id)
                    if (latest.status != module.status || latest.result != module.result) {
                        module = module.copy(status = latest.status, result = latest.result)
                    }
                    latest
                }
                if (!stopped) return module
            }
            "${first.module.status} before login. ${browser.safeSummary}"
        } else {
            if (module.status != "INTERRUPTED") return module
            // At db1080a AbstractTestModule.handleException sets FAILED before stop() marks
            // the test INTERRUPTED, even for a gateway-only condition. Preserve that result.
            val summary = when (module.result) {
                null -> "Suite interrupted after a gateway response"
                "UNKNOWN", "FAILED" -> "Suite INTERRUPTED with result ${module.result} after a gateway response"
                else -> return module
            }
            val log = readLog(id)
            if (log.none(ConformanceTransportRetry::isIssuerGatewayEntry)) return module
            if (log.any { it.result.equals("FAILURE", ignoreCase = true) && !ConformanceTransportRetry.isIssuerGatewayEntry(it) }) {
                return module
            }
            summary
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("Could not confirm issuer transport retry (${e::class.simpleName})")
        return module
    }

    currentCoroutineContext().ensureActive()
    println("Retrying ${module.testModule} once. $reason")
    return attempt().module.copy(
        retrySummary = reason,
        firstTestId = id,
        firstStatus = module.status,
        firstResult = module.result,
    )
}

private fun TestLogEntry.blocksBrowserRetry() =
    result.equals("FAILURE", ignoreCase = true) || msg?.contains("Stopping test due to alias conflict") == true

// DELETE queues a background stop. Both suite revisions publish INTERRUPTED before logging its cause.
private suspend fun cancelAndConfirm(
    id: String,
    moduleName: String,
    cancelWaiting: suspend (String) -> Boolean,
    readLog: suspend (String) -> List<TestLogEntry>,
    readInfo: suspend () -> TestRunInfo,
): Boolean = withTimeoutOrNull(5_000L) {
    val latest = readInfo()
    if (latest.status != "WAITING" || latest.result != null || !cancelWaiting(id)) return@withTimeoutOrNull false
    var confirmed = false
    while (!confirmed) {
        delay(250)
        val info = readInfo()
        if (info.result != null) return@withTimeoutOrNull false
        if (info.status == "WAITING") continue
        if (info.status != "INTERRUPTED") return@withTimeoutOrNull false
        val log = readLog(id)
        if (log.any { it.blocksBrowserRetry() }) return@withTimeoutOrNull false
        confirmed = log.any {
            it.src == moduleName && it.result == "INTERRUPTED" &&
                it.msg?.endsWith("The test was requested to stop via the conformance suite API.") == true
        }
    }
    true
} == true
