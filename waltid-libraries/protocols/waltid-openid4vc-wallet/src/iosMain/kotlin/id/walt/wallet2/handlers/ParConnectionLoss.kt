package id.walt.wallet2.handlers

import io.ktor.client.engine.darwin.DarwinHttpRequestException
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorNetworkConnectionLost

@OptIn(ExperimentalForeignApi::class)
internal actual fun Exception.isParConnectionLoss(): Boolean =
    this is DarwinHttpRequestException && origin.domain == NSURLErrorDomain && origin.code == NSURLErrorNetworkConnectionLost
