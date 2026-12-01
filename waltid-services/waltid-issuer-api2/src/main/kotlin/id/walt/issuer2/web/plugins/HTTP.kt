package id.walt.issuer2.web.plugins

import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.forwardedheaders.*
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import kotlin.time.Duration.Companion.minutes

internal val Issuer2ParRateLimit = RateLimitName("issuer2-par-endpoint")
internal const val DEFAULT_PAR_REQUESTS_PER_MINUTE = 6_000

internal fun Application.configureIssuer2ParRateLimiting(requestsPerMinute: Int = DEFAULT_PAR_REQUESTS_PER_MINUTE) {
    if (pluginOrNull(RateLimit) != null) return
    install(RateLimit) {
        register(Issuer2ParRateLimit) {
            requestKey { call -> call.request.local.remoteHost }
            rateLimiter(limit = requestsPerMinute, refillPeriod = 1.minutes)
        }
    }
}

fun Application.configureHTTP() {
    install(Compression)
    install(CORS) {
        allowHeaders { true }
        exposeHeader(ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE)
        allowMethod(HttpMethod.Options)
        allowNonSimpleContentTypes = true
        allowCredentials = true

        /*allowHost("localhost:3000")
        allowHost("127.0.0.1:3000")
        allowHost("0.0.0.0:3000")
        allowHost("host.docker.internal:3000")*/
        allowOrigins { true }
    }
    install(ForwardedHeaders) // WARNING: for security, do not include this if not behind a reverse proxy
    install(XForwardedHeaders) // WARNING: for security, do not include this if not behind a reverse proxy
}