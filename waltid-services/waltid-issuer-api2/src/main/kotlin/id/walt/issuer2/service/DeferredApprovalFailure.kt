package id.walt.issuer2.service

import id.walt.openid4vci.deferred.DeferredDecisionException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import java.net.ConnectException
import java.net.SocketTimeoutException

internal fun Exception.deferredApprovalDependencyFailure(): DeferredDecisionException? {
    val transient = generateSequence<Throwable>(this) { it.cause?.takeUnless { cause -> cause === it } }.any { cause ->
        when (cause) {
            is HttpRequestTimeoutException, is ConnectException, is SocketTimeoutException -> true
            is ResponseException -> cause.response.status.value == 429 || cause.response.status.value in 500..599
            else -> false
        }
    }
    return if (transient) {
        DeferredDecisionException(503, "Approval dependency temporarily unavailable. Retry the same request.")
    } else null
}
