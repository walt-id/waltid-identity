package id.walt.openid4vp.conformance.testplans

import id.walt.commons.testing.E2ETest
import id.walt.openid4vp.conformance.testplans.http.safeConformanceFailure
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import kotlinx.coroutines.CancellationException

// Only suite identifiers and known outcomes belong in progress messages. Configuration,
// variants, URLs, response bodies and free-form diagnostics can all contain secrets.
private val identifier = Regex("[A-Za-z0-9_-]{1,160}")
private val profileValues = setOf(
    "sd_jwt_vc", "mdoc", "authorization_code", "pre_authorization_code",
    "dpop", "mtls", "private_key_jwt", "client_attestation",
)
private val outcomes = setOf(
    "CREATED", "CONFIGURED", "RUNNING", "WAITING", "FINISHED", "INTERRUPTED",
    "PASSED", "FAILED", "REVIEW", "WARNING", "SKIPPED", "ERROR", "TIMEOUT", "BLOCKED",
    "BATCH_BINDING_UNVERIFIED",
    "PRESENTED", "REJECTED", "ABORTED", "DELIVERED", "DELIVERY_FAILED", "STORED", "ISSUER_METADATA", "INVALID_CALLBACK",
)

internal fun String.consoleId(): String = takeIf(identifier::matches) ?: "unknown"
internal fun String.consoleProfileValue(): String = takeIf { it in profileValues } ?: "unknown"
internal fun String?.consoleOutcome(): String = this?.takeIf { it in outcomes } ?: "UNKNOWN"

// E2ETest enables Ktor's full request and response logging by default, including key imports.
internal fun E2ETest.conformanceHttpClient() = testHttpClient {
    install(Logging) { level = LogLevel.NONE }
}

/** E2ETest prints the returned value or the entire failure, including nested exceptions. */
internal suspend fun <T : Any> E2ETest.conformanceStep(name: String, step: suspend () -> T): T {
    lateinit var value: T
    test(name) {
        try {
            value = step()
        } catch (cancelled: CancellationException) {
            throw CancellationException("$name cancelled")
        } catch (failure: Throwable) {
            throw IllegalStateException("$name failed (${failure.safeConformanceFailure()})")
        }
        Unit
    }.getOrThrow()
    return value
}
