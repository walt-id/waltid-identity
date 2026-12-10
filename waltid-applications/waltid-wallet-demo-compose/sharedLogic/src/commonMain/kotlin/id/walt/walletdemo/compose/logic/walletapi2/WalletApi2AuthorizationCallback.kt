package id.walt.walletdemo.compose.logic.walletapi2

import io.ktor.http.Url
import io.ktor.http.decodeURLQueryComponent

internal sealed interface WalletApi2AuthorizationCallback {
    data class Code(val code: String) : WalletApi2AuthorizationCallback
    data object Denied : WalletApi2AuthorizationCallback
    data class Invalid(val message: String) : WalletApi2AuthorizationCallback
}

internal fun parseWalletApi2AuthorizationCallback(
    callbackUri: String,
    expectedState: String?,
    expectedRedirectUri: String,
    expectedIssuer: String? = null,
    requireIssuer: Boolean = false,
): WalletApi2AuthorizationCallback {
    if (callbackUri.isBlank()) {
        return WalletApi2AuthorizationCallback.Invalid("Authorization callback is missing")
    }
    val expected = expectedState?.takeIf { it.isNotBlank() }
        ?: return WalletApi2AuthorizationCallback.Invalid("Authorization session is missing state")
    val url = try {
        Url(callbackUri)
    } catch (_: Exception) {
        return WalletApi2AuthorizationCallback.Invalid("Authorization callback is invalid")
    }
    if (url.fragment.isNotBlank()) {
        return WalletApi2AuthorizationCallback.Invalid("Authorization callback must use query parameters")
    }
    val parameters = try {
        exactQueryParameters(callbackUri)
    } catch (_: IllegalArgumentException) {
        return WalletApi2AuthorizationCallback.Invalid("Authorization callback query is invalid")
    }
    if (!matchesRedirectTarget(expectedRedirectUri, url, parameters)) {
        return WalletApi2AuthorizationCallback.Invalid("Authorization callback redirect URI does not match the issuance session")
    }
    if (callbackParameterNames.any { name -> parameters[name].orEmpty().size > 1 }) {
        return WalletApi2AuthorizationCallback.Invalid("Authorization callback contains duplicate parameters")
    }
    val state = parameters["state"]?.singleOrNull()
        ?: return WalletApi2AuthorizationCallback.Invalid("Authorization callback is missing state")
    if (!stateMatches(expected, state)) {
        return WalletApi2AuthorizationCallback.Invalid("Authorization callback state does not match the issuance session")
    }
    val issuer = parameters["iss"]?.singleOrNull()
    if (requireIssuer && issuer == null) {
        return WalletApi2AuthorizationCallback.Invalid("Authorization callback is missing the required issuer")
    }
    if (issuer != null && (issuer.isBlank() || issuer != expectedIssuer)) {
        return WalletApi2AuthorizationCallback.Invalid("Authorization callback issuer does not match the issuance session")
    }
    val error = parameters["error"]?.singleOrNull()
    if (error != null) {
        return if (error == "access_denied") {
            WalletApi2AuthorizationCallback.Denied
        } else {
            WalletApi2AuthorizationCallback.Invalid("Authorization failed: $error")
        }
    }
    val code = parameters["code"]?.singleOrNull()?.takeIf { it.isNotBlank() }
        ?: return WalletApi2AuthorizationCallback.Invalid("Authorization callback is missing code")
    return WalletApi2AuthorizationCallback.Code(code)
}

private val callbackParameterNames = listOf("code", "state", "error", "error_description", "error_uri", "iss")

private fun stateMatches(expected: String, actual: String): Boolean {
    if (expected.length != actual.length) return false
    var mismatch = 0
    for (index in expected.indices) {
        mismatch = mismatch or (expected[index].code xor actual[index].code)
    }
    return mismatch == 0
}

// Ktor Parameters combines differently cased names. OAuth parameter names are case-sensitive.
private fun exactQueryParameters(uri: String): Map<String, List<String>> =
    uri.substringBefore('#').substringAfter('?', "").split('&').filter(String::isNotEmpty).groupBy(
        { it.substringBefore('=').decodeURLQueryComponent(plusIsSpace = true) },
        { it.substringAfter('=', "").decodeURLQueryComponent(plusIsSpace = true) },
    )

private fun matchesRedirectTarget(expectedRedirectUri: String, callback: Url, parameters: Map<String, List<String>>): Boolean {
    val expected = try {
        Url(expectedRedirectUri)
    } catch (_: Exception) {
        return false
    }
    if (expected.fragment.isNotBlank()) return false
    if (expected.protocol != callback.protocol ||
        !expected.host.equals(callback.host, ignoreCase = true) ||
        expected.port != callback.port ||
        expected.normalizedPath() != callback.normalizedPath()
    ) {
        return false
    }
    return exactQueryParameters(expectedRedirectUri).all { (name, values) -> parameters[name] == values }
}

private fun Url.normalizedPath(): String = encodedPath.ifBlank { "/" }
