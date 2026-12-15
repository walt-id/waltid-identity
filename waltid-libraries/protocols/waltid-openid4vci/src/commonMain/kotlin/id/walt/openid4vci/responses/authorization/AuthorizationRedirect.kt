package id.walt.openid4vci.responses.authorization

import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.platform.urlEncode
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.responses.OpenId4VciResponseHeaders

internal fun OAuth2Provider.writeAuthorizationFailure(
    failure: AuthorizationRequestResult.Failure,
): AuthorizationResponseHttp {
    val redirect = failure.redirect ?: return writeAuthorizationError(failure.error)
    return authorizationErrorRedirect(
        redirectUri = redirect.uri,
        error = failure.error,
        state = null,
        issuer = redirect.issuer,
        headers = OpenId4VciResponseHeaders.NO_STORE_WITH_PRAGMA,
    )
}

internal fun authorizationErrorRedirect(
    redirectUri: String,
    error: OAuthError,
    state: String?,
    issuer: String?,
    headers: Map<String, String> = emptyMap(),
): AuthorizationResponseHttp {
    val parameters = buildMap {
        put("error", error.error)
        error.description?.let { put("error_description", it) }
        state?.let { put("state", it) }
        issuer?.let { put("iss", it) }
    }
    val location = appendQueryParameters(redirectUri, parameters)
    return AuthorizationResponseHttp(
        status = 302,
        redirectUri = location,
        parameters = parameters,
        headers = headers + ("Location" to location),
    )
}

internal fun appendQueryParameters(base: String, parameters: Map<String, String>): String {
    if (parameters.isEmpty()) return base
    val separator = if (base.contains("?")) "&" else "?"
    val query = parameters.entries.joinToString("&") { (key, value) ->
        "${urlEncode(key)}=${urlEncode(value)}"
    }
    return base + separator + query
}
