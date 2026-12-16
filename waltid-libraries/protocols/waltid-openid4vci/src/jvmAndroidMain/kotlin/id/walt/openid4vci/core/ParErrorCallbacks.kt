package id.walt.openid4vci.core

import java.net.URI

/** Validate static issuer registrations at configuration time, without normalizing callback strings. */
fun requireValidParErrorCallbacks(registeredParErrorCallbacks: Map<String, String>, enforcePushedAuthorizationRequests: Boolean) {
    require(registeredParErrorCallbacks.isEmpty() || enforcePushedAuthorizationRequests) {
        "registeredParErrorCallbacks requires enforcePushedAuthorizationRequests"
    }
    registeredParErrorCallbacks.forEach { (clientId, callback) ->
        require(clientId.isNotBlank()) { "registeredParErrorCallbacks requires a non-blank client ID" }
        val uri = runCatching { URI(callback) }.getOrNull()
        require(uri?.scheme.equals("https", ignoreCase = true) && uri?.host != null &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            (uri.port == -1 || uri.port in 1..65535)
        ) {
            "registeredParErrorCallbacks requires an absolute HTTPS URI without user info, a query, or a fragment"
        }
    }
}
