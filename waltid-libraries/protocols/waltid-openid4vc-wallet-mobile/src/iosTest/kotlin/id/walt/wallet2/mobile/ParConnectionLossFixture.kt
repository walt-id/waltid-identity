package id.walt.wallet2.mobile

import io.ktor.client.engine.darwin.DarwinHttpRequestException
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSError
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorNetworkConnectionLost

@OptIn(ExperimentalForeignApi::class)
internal actual fun parConnectionLossForTest(): Exception =
    DarwinHttpRequestException(NSError.errorWithDomain(NSURLErrorDomain, NSURLErrorNetworkConnectionLost, null))
