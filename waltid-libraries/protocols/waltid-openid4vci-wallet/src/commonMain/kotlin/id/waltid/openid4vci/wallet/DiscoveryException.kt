package id.waltid.openid4vci.wallet

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.IOException

/** A failed offer or metadata read. URLs, peer text, HTTP responses and raw causes are omitted. */
sealed class DiscoveryException private constructor(message: String) : Exception(message) {
    /** The transport deadline expired while the calling coroutine was still active. */
    class Timeout internal constructor() : DiscoveryException("Discovery fetch timed out")

    /** The request or response body could not be transferred. */
    class Network internal constructor() : DiscoveryException("Discovery fetch failed (network error)")

    /** The peer returned a non-success status. */
    class Http internal constructor(val statusCode: Int) : DiscoveryException("Discovery fetch failed (HTTP $statusCode)") {
        /** A missing or retired resource can be skipped in favor of a more informative fallback failure. */
        val missing: Boolean get() = statusCode == 404 || statusCode == 410
    }
}

internal suspend fun Exception.discoveryFailure(decoding: Boolean): Exception {
    currentCoroutineContext().ensureActive()
    return when (this) {
        is TimeoutCancellationException, is HttpRequestTimeoutException, is SocketTimeoutException,
        is ConnectTimeoutException -> DiscoveryException.Timeout()
        is CancellationException -> throw this
        is ResponseException -> DiscoveryException.Http(response.status.value)
        is IOException -> DiscoveryException.Network()
        else -> if (decoding) IllegalArgumentException("Invalid discovery response (parse error)")
            else DiscoveryException.Network()
    }
}
