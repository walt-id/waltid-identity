package id.waltid.openid4vp.wallet

import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import io.ktor.http.decodeURLPart
import io.ktor.http.decodeURLQueryComponent

internal fun String?.isDirectPostModeValue(): Boolean = this == "direct_post" || this == "direct_post.jwt"

internal fun AuthorizationRequest.hasForbiddenDirectPostRedirect(): Boolean =
    responseMode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES && redirectUri != null

internal fun AuthorizationRequest.requireNoDirectPostRedirect() {
    require(!hasForbiddenDirectPostRedirect()) { "A direct post request must omit redirect_uri" }
}

internal fun AuthorizationRequest.walletResponseMode(): OpenID4VPResponseMode? =
    responseMode ?: when (responseType) {
        OpenID4VPResponseType.VP_TOKEN,
        OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
        -> OpenID4VPResponseMode.FRAGMENT

        OpenID4VPResponseType.CODE -> OpenID4VPResponseMode.QUERY
        null -> null
    }

internal fun AuthorizationRequest.requireWalletResponseMode(): OpenID4VPResponseMode =
    requireNotNull(walletResponseMode()) { "Authorization Request response mode cannot be determined" }

/** The wallet cannot choose a safe HTTP callback when both destinations are present. */
class ConflictingPresentationDestinationsException :
    IllegalArgumentException("Authorization Request cannot contain both response_uri and redirect_uri")

internal fun AuthorizationRequest.httpDestination(mode: OpenID4VPResponseMode? = walletResponseMode()): String? {
    if (mode in OpenID4VPResponseMode.DC_API_RESPONSES) return null
    if (responseUri != null && redirectUri != null) throw ConflictingPresentationDestinationsException()
    return if (mode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) responseUri else redirectUri
}

internal fun AuthorizationRequest.requireHttpDestination(mode: OpenID4VPResponseMode): String {
    if (mode in OpenID4VPResponseMode.DC_API_RESPONSES) {
        throw UnsupportedOperationException("Digital Credentials API response modes are not supported by this wallet flow")
    }
    val destination = httpDestination(mode)
    require(!destination.isNullOrBlank()) {
        val parameter = if (mode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) "response_uri" else "redirect_uri"
        "Authorization Request $parameter is required; an error response cannot be sent safely"
    }
    if (mode !in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) {
        // RFC 6749 §3.1.2 permits an existing query, but no fragment. Refuse ambiguous
        // response fields before signing, including when reporting an error to a registered URI.
        require(destination.isAbsoluteContinuation() && '#' !in destination) {
            "redirect_uri must be an absolute callback without a fragment"
        }
        val query = destination.substringAfter('?', "")
        require(query.splitToSequence('&').none { it.substringBefore('=').decodeURLQueryComponent() in responseNames }) {
            "redirect_uri already contains an authorization response parameter"
        }
    }
    return destination
}

private val responseNames = setOf("vp_token", "id_token", "state", "error", "error_description", "error_uri")

private val continuationSyntax = Regex("""[A-Za-z][A-Za-z0-9+.-]*:[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+""")
private val hostAndPort = Regex("""(\[[0-9A-Fa-f:.]+\]|[^\[\]:@]+)(?::([0-9]+))?""")
private val ipv6Group = Regex("[0-9A-Fa-f]{1,4}")
private val invalidEscape = Regex("%(?![0-9A-Fa-f]{2})")

// Keep the original bytes. The host must also allow the scheme and destination before opening it.
internal fun String.isAbsoluteContinuation(): Boolean {
    if (!continuationSyntax.matches(this) || invalidEscape.containsMatchIn(this) || count { it == '#' } > 1) return false
    val scheme = substringBefore(':').lowercase()
    if (scheme in setOf("javascript", "data", "file", "intent", "content")) return false

    val rest = substringAfter(':')
    val hasAuthority = rest.startsWith("//")
    val authority = if (hasAuthority) rest.drop(2).takeWhile { it != '/' && it != '?' && it != '#' } else ""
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
