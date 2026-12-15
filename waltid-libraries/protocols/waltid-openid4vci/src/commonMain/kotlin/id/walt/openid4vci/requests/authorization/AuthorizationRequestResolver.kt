package id.walt.openid4vci.requests.authorization

import id.walt.openid4vci.core.PushedAuthorizationConfig
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult.Failure
import id.walt.openid4vci.responses.par.PushedAuthorizationResponse
import id.walt.openid4vci.validation.AuthorizationRequestValidator
import kotlin.time.Clock

internal class AuthorizationRequestResolver(
    private val pushedAuthorizationConfig: PushedAuthorizationConfig?,
    private val validator: AuthorizationRequestValidator,
    private val issuer: String?,
) {
    sealed interface Resolution {
        data object Direct : Resolution
        data class Pushed(val requestId: String, val request: AuthorizationRequest) : Resolution
        data class Rejected(val failure: Failure) : Resolution
    }

    suspend fun resolve(parameters: Map<String, List<String>>): Resolution {
        val requestUris = parameters["request_uri"].orEmpty()
        if (requestUris.size > 1) {
            return reject(OAuthErrorCodes.INVALID_REQUEST, "Multiple values for request_uri not allowed")
        }

        val requestUri = requestUris.singleOrNull()?.takeIf { it.isNotBlank() }
        val required = pushedAuthorizationConfig?.enforcePushedAuthorizationRequests?.invoke() == true
        if (requestUri == null) {
            if (!required) return Resolution.Direct

            val error = OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Pushed authorization requests are required")
            val redirect = if ("request_uri" in parameters) null else registeredRedirect(parameters)
            return Resolution.Rejected(Failure(error, Failure.Reason.PAR_REQUIRED, redirect))
        }

        if (pushedAuthorizationConfig == null) {
            return reject(OAuthErrorCodes.INVALID_REQUEST_URI, "request_uri is not supported")
        }

        val clientIds = parameters["client_id"].orEmpty()
        val clientId = when (clientIds.size) {
            0 -> return reject(OAuthErrorCodes.INVALID_REQUEST, "client_id is required when using request_uri")
            1 -> clientIds.single()
            else -> return reject(OAuthErrorCodes.INVALID_REQUEST, "Multiple values for client_id not allowed")
        }

        val requestUriPrefix = pushedAuthorizationConfig.requestUriPrefix
        val requestId = PushedAuthorizationResponse.extractRequestId(requestUri, requestUriPrefix)
            ?: return reject(
                if (required && !requestUri.startsWith(requestUriPrefix)) OAuthErrorCodes.INVALID_REQUEST
                else OAuthErrorCodes.INVALID_REQUEST_URI,
                "request_uri is invalid",
            )

        val entry = pushedAuthorizationConfig.repository.get(requestId, Clock.System.now())
            ?: return Resolution.Rejected(Failure(
                OAuthError(OAuthErrorCodes.INVALID_REQUEST_URI, "request_uri is invalid, expired, or already consumed"),
                Failure.Reason.PAR_REQUEST_UNAVAILABLE,
                registeredRedirect(parameters),
            ))

        if (entry.clientId != clientId) {
            return Resolution.Rejected(Failure(
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "client_id mismatch between pushed and authorization requests"),
                Failure.Reason.PAR_CLIENT_MISMATCH,
                registeredRedirect(parameters),
            ))
        }

        if (entry.authorizationRequest.dpopBinding == null) {
            return reject(OAuthErrorCodes.INVALID_REQUEST_URI, "Push a new authorization request")
        }
        return Resolution.Pushed(requestId, entry.authorizationRequest)
    }

    private fun registeredRedirect(parameters: Map<String, List<String>>): Failure.RegisteredRedirect? {
        if ("request" in parameters) return null
        val clientId = parameters["client_id"]?.singleOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val supplied = parameters["redirect_uri"]?.singleOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val registered = validator.resolveRegisteredRedirectUri(clientId) ?: return null
        return if (registered == supplied) Failure.RegisteredRedirect(registered, issuer) else null
    }

    private fun reject(code: String, description: String): Resolution.Rejected =
        Resolution.Rejected(Failure(OAuthError(code, description)))
}
