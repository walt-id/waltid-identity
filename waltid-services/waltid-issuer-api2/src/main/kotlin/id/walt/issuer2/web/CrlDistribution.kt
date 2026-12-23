package id.walt.issuer2.web

import id.walt.commons.web.plugins.publicCorsRoute
import id.walt.issuer2.config.CrlDistributionConfig
import id.walt.issuer2.service.crl.CrlDistributionService
import io.github.smiley4.ktoropenapi.get
import io.ktor.http.ContentDisposition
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
import io.ktor.server.routing.routing
import io.swagger.v3.oas.models.media.BinarySchema
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.seconds

private val crlMediaType = ContentType("application", "pkix-crl")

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
            val disposition = ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, point.name)
            publicCorsRoute("/crl/${point.name}").get({
                summary = "Download the current signed certificate revocation list"
                request {
                    headerParameter<String>(HttpHeaders.IfNoneMatch) {
                        description = "Return 304 when the current ETag matches."
                        required = false
                    }
                }
                response {
                    HttpStatusCode.OK to {
                        description = "CA-signed CRL in DER format"
                        body(BinarySchema()) { mediaTypes(crlMediaType) }
                        header<String>(HttpHeaders.ContentDisposition) { description = "Attachment with the configured CRL filename" }
                        header<String>(HttpHeaders.ETag) { description = "Strong ETag for the signed bytes" }
                    }
                    HttpStatusCode.NotModified to {
                        description = "The cached CRL is current"
                        header<String>(HttpHeaders.ETag) { description = "Current CRL ETag" }
                    }
                    HttpStatusCode.NotFound to { description = "Unknown distribution point" }
                    HttpStatusCode.ServiceUnavailable to { description = "No current verified CRL is available" }
                }
            }) {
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
                if (matches) return@get call.respond(HttpStatusCode.NotModified)
                call.response.header(HttpHeaders.ContentDisposition, disposition.toString())
                call.respondBytes(copy.der, crlMediaType)
            }
        }
    }
}
