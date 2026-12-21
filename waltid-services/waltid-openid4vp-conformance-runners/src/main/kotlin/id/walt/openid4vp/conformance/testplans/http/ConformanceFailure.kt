package id.walt.openid4vp.conformance.testplans.http

import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.runner.ConformanceTransportRetry
import id.walt.openid4vp.conformance.utils.JsonUtils.lenientJson
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.serialization.JsonConvertException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.IOException

/** Never chain the original cause. Ktor and JSON exceptions may contain a URL, body or key. */
internal class ConformanceOperationException(
    operation: String,
    category: String,
    status: Int? = null,
    failure: Throwable? = null,
) : IllegalStateException(
    "$operation: " + (status?.let { "HTTP $it, " } ?: "") +
        "$category (${failure?.javaClass?.simpleName ?: "ConformanceOperationException"})",
)

/** Keep a more specific request operation when the runner only knows the surrounding stage. */
internal fun Throwable.asConformanceFailure(operation: String, status: Int? = null): ConformanceOperationException {
    when (this) {
        is CancellationException -> throw this
        is ConformanceOperationException -> return this
        is ConformanceStateRequestException -> {
            val category = if (ConformanceTransportRetry.isConnectionReset(this)) "connection reset" else reason
            return ConformanceOperationException(this.operation, category, failure = cause ?: this)
        }
        is ResponseException ->
            return ConformanceOperationException(operation, "HTTP failure", response.status.value, this)
    }
    val category = when {
        this is HttpRequestTimeoutException -> "request timeout"
        this is SerializationException || this is JsonConvertException -> "invalid response"
        ConformanceTransportRetry.isConnectionReset(this) -> "connection reset"
        this is IOException -> "transport failure"
        this is SuiteReachedTerminalBeforeReady -> "terminal before ready"
        else -> "execution failure"
    }
    return ConformanceOperationException(operation, category, status, this)
}

internal fun Throwable.safeConformanceFailure(operation: String) = asConformanceFailure(operation).safeConformanceFailure()

internal fun Throwable.failedPlan(name: String) = TestPlanResult(
    testName = name,
    conformanceTestId = "N/A",
    blockerReason = safeConformanceFailure("Run test plan"),
)

/** A decoder failure can include the entire payload even when the HTTP exchange succeeded. */
internal suspend inline fun <reified T> HttpResponse.conformanceBody(operation: String): T {
    if (!status.isSuccess()) throw ConformanceOperationException(operation, "HTTP failure", status.value)
    return try {
        body<T>()
    } catch (failure: Exception) {
        throw failure.asConformanceFailure(operation, status.value)
    }
}

/** Reject an HTTP error before interpreting the body as a successful suite object. */
internal suspend inline fun <reified T> conformanceObject(
    operation: String,
    request: () -> HttpResponse,
    issuerCreation: IssuerCreation? = null,
    validate: (T) -> Unit = {},
): T {
    var status: Int? = null
    try {
        val response = request()
        status = response.status.value
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            throw ConformanceOperationException(operation, suiteFailureCategory(text, "HTTP failure", issuerCreation), status)
        }
        val body = lenientJson.decodeFromString<JsonObject>(text)
        if ("error" in body) {
            throw ConformanceOperationException(operation, suiteFailureCategory(text, "suite error", issuerCreation), status)
        }
        return lenientJson.decodeFromJsonElement<T>(body).also(validate)
    } catch (failure: Exception) {
        throw failure.asConformanceFailure(operation, status)
    }
}

// The issuer runner classifies creation failures using these keywords. Only fixed labels may
// leave this boundary. Wallet and verifier failures remain blocked regardless of the category.
internal enum class IssuerCreation { PLAN, TEST }

internal fun suiteFailureCategory(text: String, category: String, issuerCreation: IssuerCreation?): String {
    if (issuerCreation == null || "\"error\"" !in text) return category
    val message = text.lowercase()
    if (issuerCreation == IssuerCreation.TEST) {
        val blocker = listOf("waiting", "user interaction", "oauth login", "credential offer", "cloudflare quick tunnel", "timeout")
            .firstOrNull { it in message }
        return if (blocker == null) category else "$category, $blocker"
    }
    return when {
        "no test modules" in message || "not applicable" in message -> "$category, not applicable"
        "unknown variant" in message || "invalid variant" in message || "unsupported variant" in message ->
            "$category, invalid variant"
        "missing" in message || "required" in message || "config" in message || "credential_offer" in message ->
            "$category, configuration"
        else -> category
    }
}
