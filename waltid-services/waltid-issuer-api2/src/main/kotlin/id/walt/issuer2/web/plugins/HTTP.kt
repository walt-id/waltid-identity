package id.walt.issuer2.web.plugins

import id.walt.commons.web.plugins.configureCors
import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders
import io.ktor.server.application.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.forwardedheaders.*

fun Application.configureHTTP() {
    install(Compression)
    configureCors {
        exposeHeader(ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE)
        // Configure exact browser origins with corsAllowedOrigins in web.conf.
        /*allowHost("localhost:3000")
        allowHost("127.0.0.1:3000")
        allowHost("0.0.0.0:3000")
        allowHost("host.docker.internal:3000")*/
    }
    install(ForwardedHeaders) // WARNING: for security, do not include this if not behind a reverse proxy
    install(XForwardedHeaders) // WARNING: for security, do not include this if not behind a reverse proxy
}
