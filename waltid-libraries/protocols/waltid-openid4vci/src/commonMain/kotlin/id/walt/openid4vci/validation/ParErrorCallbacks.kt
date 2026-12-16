package id.walt.openid4vci.validation

import io.ktor.http.URLParserException
import io.ktor.http.Url

/** Validate static issuer registrations at configuration time, without normalizing callback strings. */
fun requireValidParErrorCallbacks(
    registeredParErrorCallbacks: Map<String, String>,
    enforcePushedAuthorizationRequests: Boolean,
) {
    require(registeredParErrorCallbacks.isEmpty() || enforcePushedAuthorizationRequests) {
        "registeredParErrorCallbacks requires enforcePushedAuthorizationRequests"
    }
    registeredParErrorCallbacks.forEach { (clientId, callback) ->
        require(clientId.isNotBlank()) { "registeredParErrorCallbacks requires a non-blank client ID" }
        require(isValidCallback(callback)) {
            "registeredParErrorCallbacks requires an absolute HTTPS URI without user info, a query, or a fragment"
        }
    }
}

private val invalidEscape = Regex("%(?![0-9a-fA-F]{2})")
private val hostLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?")
private val ipv6Scope = Regex("[a-zA-Z0-9._]+")
private val ipv6Group = Regex("[0-9a-fA-F]{1,4}")

private fun isValidCallback(value: String): Boolean {
    // Ktor can supply a default host and normalize escapes. Check the original spelling first.
    if (!value.startsWith("https://", ignoreCase = true)) return false
    val rest = value.substringAfter("://")
    val authority = rest.substringBefore('/')
    if (authority.isEmpty() || '@' in authority) return false
    val path = rest.substringAfter('/', "")
    if ('[' in path || ']' in path || invalidEscape.containsMatchIn(path)) return false
    if (value.any { it.isWhitespace() || it.isISOControl() || it in "?#\\<>\"{}|^`" }) return false

    val url = try {
        Url(value)
    } catch (_: URLParserException) {
        return false
    } catch (_: IllegalArgumentException) {
        return false
    }
    val host = url.host
    if (!authority.startsWith(host, ignoreCase = true)) return false
    val suffix = authority.drop(host.length)
    if (suffix.isNotEmpty() && !suffix.startsWith(':')) return false
    val port = suffix.removePrefix(":")
    if (port.isNotEmpty() && (port.any { it !in '0'..'9' } || port.toIntOrNull() !in 1..65535)) return false

    if (host.startsWith('[') && host.endsWith(']')) {
        val literal = host.substring(1, host.lastIndex)
        if ('%' in literal && !ipv6Scope.matches(literal.substringAfter('%'))) return false
        return isIpv6Literal(literal.substringBefore('%'))
    }
    val labels = host.removeSuffix(".").split('.')
    if (labels.size > 1 && labels.last().firstOrNull()?.isDigit() == true) return isIpv4Literal(host)
    return labels.all(hostLabel::matches)
}

private fun isIpv4Literal(host: String): Boolean {
    val octets = host.split('.')
    return octets.size == 4 && octets.all { it.isNotEmpty() && it.all(Char::isDigit) && it.toUByteOrNull() != null }
}

private fun isIpv6Literal(host: String): Boolean {
    // An embedded IPv4 address occupies two of the eight groups.
    val address = if ('.' in host) {
        if (!isIpv4Literal(host.substringAfterLast(':'))) return false
        host.substringBeforeLast(':') + ":0:0"
    } else host
    val sides = address.split("::", limit = 3)
    val groups = sides.filter(String::isNotEmpty).flatMap { it.split(':') }
    if (!groups.all(ipv6Group::matches)) return false
    return when (sides.size) {
        1 -> groups.size == 8
        2 -> groups.size < 8
        else -> false
    }
}
