package id.waltid.openid4vci.wallet

import io.ktor.client.plugins.ResponseException
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException

/** Only the failure stage and HTTP status may appear in SDK diagnostics. */
internal sealed class DiscoveryFailure(val summary: String) {
    class Network(val cause: Exception) : DiscoveryFailure("network error")
    class Invalid(val cause: Exception) : DiscoveryFailure("parse error")
    class Http(val response: HttpResponse) : DiscoveryFailure("HTTP ${response.status.value}")

    fun exception(diagnostic: String): Exception = when (this) {
        is Network -> IOException(diagnostic, cause)
        is Invalid -> IllegalArgumentException(diagnostic, cause)
        is Http -> object : ResponseException(response, "") { override val message = diagnostic }
    }

    companion object {
        fun request(error: Exception): DiscoveryFailure = when (error) {
            is CancellationException -> throw error
            is ResponseException -> Http(error.response)
            else -> Network(error)
        }

        fun content(error: Exception): DiscoveryFailure = when (error) {
            is CancellationException -> throw error
            is IOException, is ResponseException -> request(error)
            else -> Invalid(error)
        }
    }
}

internal fun List<DiscoveryFailure>.resolutionException(what: String): Exception {
    // An absent well-known endpoint permits fallback. Preserve the first substantive failure in discovery order.
    val primary = firstOrNull { it !is DiscoveryFailure.Http ||
        it.response.status !in setOf(HttpStatusCode.NotFound, HttpStatusCode.Gone) } ?: first()
    val message = "Failed to resolve $what. Tried $size endpoint(s): ${joinToString { it.summary }}"
    return primary.exception(message).also { result ->
        for (failure in this) if (failure !== primary) result.addSuppressed(failure.exception(failure.summary))
    }
}
