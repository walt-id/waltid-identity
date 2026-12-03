package id.walt.issuer2.web

import id.walt.issuer2.config.CrlDistributionConfig
import id.walt.issuer2.service.crl.CrlDistributionService
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseHeaderValue
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.http.content.suppressCompression
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.seconds

internal fun Application.installCrlDistribution(
    config: CrlDistributionConfig,
    service: CrlDistributionService = CrlDistributionService(config),
) {
    // The synchronous Ktor module must finish its first load before accepting requests.
    runBlocking { service.refresh() }
    val refreshJob = launch {
        while (true) {
            delay(config.refreshIntervalSeconds.seconds)
            service.refresh()
        }
    }
    refreshJob.invokeOnCompletion { service.close() }
    monitor.subscribe(ApplicationStopping) { refreshJob.cancel() }

    routing {
        for (point in config.points) {
            get("/crl/${point.name}") {
                call.suppressCompression()
                val copy = service.current(point.name)
                if (copy == null) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    return@get call.respond(HttpStatusCode.ServiceUnavailable)
                }
                call.response.header(HttpHeaders.CacheControl, "public, no-cache, must-revalidate, no-transform")
                call.response.header(HttpHeaders.ETag, copy.etag)
                val matches = call.request.headers.getAll(HttpHeaders.IfNoneMatch).orEmpty().any { header ->
                    header.trim() == "*" || parseHeaderValue(header).any { it.value.removePrefix("W/") == copy.etag }
                }
                if (matches) call.respond(HttpStatusCode.NotModified)
                else call.respondBytes(copy.der, ContentType("application", "pkix-crl"))
            }
        }
    }
}
