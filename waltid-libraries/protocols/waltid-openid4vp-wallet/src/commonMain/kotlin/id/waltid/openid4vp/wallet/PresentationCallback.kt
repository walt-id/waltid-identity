package id.waltid.openid4vp.wallet

import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import io.ktor.http.decodeURLPart
import io.ktor.http.decodeURLQueryComponent

private val responseNames = setOf("vp_token", "id_token", "state", "error", "error_description", "error_uri")
private val callbackSyntax = Regex("""[A-Za-z][A-Za-z0-9+.-]*:[A-Za-z0-9._~:/?\[\]@!$&'()*+,;=%-]+""")
private val hostAndPort = Regex("""(\[[0-9A-Fa-f:.]+\]|[^\[\]:@]+)(?::([0-9]+))?""")
private val ipv6Group = Regex("[0-9A-Fa-f]{1,4}")
private val invalidEscape = Regex("%(?![0-9A-Fa-f]{2})")

// Bind the same destination that the response mode will use. A second URI must never
// stand in for the callback during client authentication.
internal fun AuthorizationRequest.httpDestination(): String? {
    val mode = walletResponseMode()
    if (mode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) return responseUri
    if (mode in OpenID4VPResponseMode.DC_API_RESPONSES) return responseUri ?: redirectUri
    return unambiguousRedirectUri()
}

internal fun AuthorizationRequest.hasForbiddenDirectPostRedirect(): Boolean =
    responseMode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES && redirectUri != null

internal fun String?.isDirectPostModeValue(): Boolean = this == "direct_post" || this == "direct_post.jwt"

internal fun String.isHttpCallbackUri(): Boolean =
    substringBefore(':').lowercase() in setOf("http", "https") && isCallbackUri()

private fun AuthorizationRequest.unambiguousRedirectUri(): String? {
    require(responseUri == null || redirectUri == null) { "A redirect response cannot also specify response_uri" }
    return redirectUri
}

// RFC 6749 §3.1.2 requires an absolute URI without a fragment. Inspect the query without
// rebuilding it, so even repeated keys, empty fields and the spelling of escapes survive.
internal fun AuthorizationRequest.requireCallback(): String {
    val target = requireNotNull(unambiguousRedirectUri()) {
        "Authorization Request redirect_uri is required; an error response cannot be sent safely"
    }
    require(target.isCallbackUri()) { "redirect_uri must be an absolute callback without a fragment" }
    val query = target.substringAfter('?', "")
    require(query.splitToSequence('&').none { it.substringBefore('=').decodeURLQueryComponent() in responseNames }) {
        "redirect_uri already contains an authorization response parameter"
    }
    return target
}

private fun String.isCallbackUri(): Boolean {
    if (!callbackSyntax.matches(this) || invalidEscape.containsMatchIn(this)) return false
    val scheme = substringBefore(':').lowercase()
    if (scheme in setOf("javascript", "data", "file", "intent", "content")) return false

    val rest = substringAfter(':')
    val hasAuthority = rest.startsWith("//")
    val authority = if (hasAuthority) rest.drop(2).takeWhile { it != '/' && it != '?' } else ""
    val pathAndQuery = if (hasAuthority) rest.drop(2 + authority.length) else rest
    if ('[' in pathAndQuery || ']' in pathAndQuery) return false
    val isHttpScheme = scheme == "http" || scheme == "https"
    if (authority.isEmpty()) return !isHttpScheme

    val (host, port) = hostAndPort.matchEntire(authority)?.destructured ?: return false
    if (port.isNotEmpty() && port.toIntOrNull() !in 0..65535) return false
    if (host.startsWith('[')) return host.drop(1).dropLast(1).isIpv6Literal()

    // Check forbidden domain code points after decoding. Ktor replaces malformed UTF-8 with U+FFFD.
    return !isHttpScheme || host.decodeURLPart().none { it <= ' ' || it in "\u007F\uFFFD#%/:<>?@[\\]^|" }
}

private fun String.isIpv6Literal(): Boolean {
    // An embedded IPv4 address occupies the last two groups.
    val address = if ('.' in this) {
        val octets = substringAfterLast(':').split('.')
        if (octets.size != 4 || octets.any { it.toUByteOrNull()?.toString() != it }) return false
        substringBeforeLast(':') + ":0:0"
    } else this
    val sides = address.split("::", limit = 3)
    val groups = sides.filter { it.isNotEmpty() }.flatMap { it.split(':') }
    if (!groups.all(ipv6Group::matches)) return false
    return when (sides.size) {
        1 -> groups.size == 8
        2 -> groups.size < 8
        else -> false
    }
}
