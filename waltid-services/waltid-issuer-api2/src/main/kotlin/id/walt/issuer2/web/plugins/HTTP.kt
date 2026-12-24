package id.walt.issuer2.web.plugins

import id.walt.commons.web.plugins.configureCors
import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders
import io.ktor.server.application.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.forwardedheaders.*

fun Application.configureHTTP() {
    install(Compression)
    // Trusted browser origins come from corsAllowedOrigins in web.conf. Protocol routes accept any origin by default.
    configureCors(exposedHeaders = setOf(ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE))
    install(ForwardedHeaders) // WARNING: for security, do not include this if not behind a reverse proxy
    install(XForwardedHeaders) // WARNING: for security, do not include this if not behind a reverse proxy
}
