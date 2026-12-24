package id.walt.openid4vp.conformance.testplans.runner

import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.plans.vci.issuer.IssuerVariantModuleRunResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class IssuerModuleAttempt(
    val module: IssuerVariantModuleRunResult,
    val browserFailure: IssuerBrowserDiagnostic? = null,
)

/** One shared retry budget. Every attempt creates a new suite test and owns its offers and proof evidence. */
internal suspend fun runIssuerModuleWithRetry(
    readLog: suspend (String) -> List<TestLogEntry>,
    cancelWaiting: suspend (String) -> Boolean,
    attempt: suspend () -> IssuerModuleAttempt,
): IssuerVariantModuleRunResult {
    val first = attempt()
    val module = first.module
    val id = module.testId?.takeIf { it.isNotBlank() } ?: return module
    if (module.accepted) return module

    val reason = try {
        val browser = first.browserFailure
        if (browser != null) {
            if (!browser.transientBeforeLogin || module.result != null ||
                module.status !in setOf("WAITING", "INTERRUPTED")
            ) return module
            if (readLog(id).any { it.result.equals("FAILURE", ignoreCase = true) }) return module
            if (module.status == "WAITING" && !cancelWaiting(id)) return module
            "${module.status} before login. ${browser.safeSummary}"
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
            if (!ConformanceTransportRetry.interruptedByGateway(module.status, log)) return module
            if (log.any { it.result.equals("FAILURE", ignoreCase = true) && !ConformanceTransportRetry.isGatewayEntry(it) }) {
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
    return attempt().module.copy(retrySummary = reason)
}
