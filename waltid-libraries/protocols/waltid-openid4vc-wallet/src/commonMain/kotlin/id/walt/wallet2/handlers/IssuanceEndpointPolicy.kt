package id.walt.wallet2.handlers

import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata
import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.SendingRequest
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.URLProtocol
import io.ktor.http.Url

/** Mobile issuance accepts cleartext only for exact origins chosen by the development host. */
internal class IssuanceEndpointPolicy(developmentHttpOrigins: Set<String>) {
    private val exceptions = developmentHttpOrigins.mapTo(mutableSetOf()) { value ->
        val url = parse(value)
        require(url.protocol == URLProtocol.HTTP && value.substringAfter("://").none { it in "/?" }) {
            "A development origin must be an HTTP scheme, host and optional port"
        }
        url.origin()
    }

    // Also guard the actual destination of derived requests and any transport redirect.
    // Scope this to the issuance client so different wallets cannot share HTTP exceptions.
    fun client(base: HttpClient): HttpClient = base.config {
        followRedirects = false
        install(createClientPlugin("IssuanceEndpoints") {
            on(SendingRequest) { request, _ -> endpoint(request.url.build().toString()) }
        })
    }

    fun identifier(value: String) {
        require('?' !in value) { "An issuer identifier cannot contain a query" }
        endpoint(value)
    }

    fun endpoint(value: String) {
        require(allows(value)) { "Issuance requires an absolute HTTPS endpoint" }
    }

    fun allows(value: String): Boolean {
        val url = try { parse(value) } catch (_: IllegalArgumentException) { return false }
        return url.protocol == URLProtocol.HTTPS || (url.protocol == URLProtocol.HTTP && url.origin() in exceptions)
    }

    fun check(metadata: CredentialIssuerMetadata) {
        identifier(metadata.credentialIssuer)
        listOfNotNull(metadata.credentialEndpoint, metadata.deferredCredentialEndpoint,
            metadata.nonceEndpoint, metadata.notificationEndpoint).forEach(::endpoint)
    }

    fun check(metadata: AuthorizationServerMetadata) {
        identifier(metadata.issuer)
        listOfNotNull(metadata.tokenEndpoint, metadata.authorizationEndpoint,
            metadata.pushedAuthorizationRequestEndpoint, metadata.challengeEndpoint).forEach(::endpoint)
    }

    fun checkAuthorizationQuery(endpoint: String) {
        // RFC 6749 §3.1 retains endpoint query values. Reject controls supplied by the wallet
        // or by its pushed request before appending parameters or submitting PAR.
        val reserved = setOf("response_type", "client_id", "redirect_uri", "state", "authorization_details",
            "scope", "resource", "issuer_state", "code_challenge", "code_challenge_method", "dpop_jkt", "request", "request_uri")
        require(Url(endpoint).parameters.names().none { it.lowercase() in reserved }) {
            "Authorization endpoint query conflicts with the wallet request"
        }
    }

    private fun Url.origin() = host.lowercase() to port

    private fun parse(value: String): Url {
        // Ktor supplies defaults (including localhost) for incomplete URLs. Check the raw authority first.
        val authority = value.substringAfter("://", "").substringBefore('/').substringBefore('?')
        require((value.startsWith("https://", true) || value.startsWith("http://", true)) &&
            authority.substringBefore(':').isNotEmpty() && authority.none { it in "@%*" } &&
            value.none { it.isWhitespace() || it.isISOControl() || it in "#\\" })
        return try {
            Url(value).also {
                require(it.host.isNotBlank())
                // Ktor represents an omitted port as zero. Never accept an explicit zero or empty port.
                if (':' in authority.substringAfter(']')) require(it.specifiedPort in 1..65535)
            }
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid issuance URL")
        }
    }
}
