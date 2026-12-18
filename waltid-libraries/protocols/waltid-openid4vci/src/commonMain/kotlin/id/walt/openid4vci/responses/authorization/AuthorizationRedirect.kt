package id.walt.openid4vci.responses.authorization

import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.platform.urlEncode

internal fun authorizationErrorRedirect(
    redirectUri: String,
    error: OAuthError,
    state: String?,
    issuer: String?,
    headers: Map<String, String> = emptyMap(),
    status: Int = 302,
): AuthorizationResponseHttp {
    val parameters = buildMap {
        put("error", error.error)
        error.description?.let { put("error_description", it) }
        state?.let { put("state", it) }
        issuer?.let { put("iss", it) }
    }
    val location = appendQueryParameters(redirectUri, parameters)
    return AuthorizationResponseHttp(
        status = status,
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
