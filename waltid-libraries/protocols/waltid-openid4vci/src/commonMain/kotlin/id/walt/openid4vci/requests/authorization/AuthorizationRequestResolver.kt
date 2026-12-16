package id.walt.openid4vci.requests.authorization

import id.walt.openid4vci.core.PushedAuthorizationConfig
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult.Failure
import id.walt.openid4vci.responses.par.PushedAuthorizationResponse
import id.walt.openid4vci.validation.optionalSingle
import id.walt.openid4vci.validation.rejectDuplicate
import kotlinx.serialization.SerializationException
import kotlin.time.Clock

internal class AuthorizationRequestResolver(
    private val pushedAuthorizationConfig: PushedAuthorizationConfig?,
) {
    sealed interface Resolution {
        data object Direct : Resolution
        data class Pushed(val request: AuthorizationRequest) : Resolution
        data class Rejected(val failure: Failure) : Resolution
    }

    suspend fun resolve(
        parameters: Map<String, List<String>>,
        revalidate: suspend (Map<String, List<String>>) -> AuthorizationRequestResult,
    ): Resolution {
        val requestUri: String?
        val clientId: String?
        try {
            parameters.rejectDuplicate("request_uri")
            parameters.rejectDuplicate("client_id")
            requestUri = parameters.optionalSingle("request_uri")
            clientId = parameters.optionalSingle("client_id")
        } catch (e: SerializationException) {
            return reject(OAuthErrorCodes.INVALID_REQUEST, e.message ?: "Invalid authorization parameters")
        }
        val required = pushedAuthorizationConfig?.enforcePushedAuthorizationRequests?.invoke() == true
        if (requestUri == null) {
            if (!required) return Resolution.Direct

            val error = OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Pushed authorization requests are required")
            val redirect = if ("request_uri" in parameters) null else registeredRedirect(clientId, parameters)
            return Resolution.Rejected(Failure(error, Failure.Reason.PAR_REQUIRED, redirect))
        }

        if (pushedAuthorizationConfig == null) {
            return reject(OAuthErrorCodes.INVALID_REQUEST_URI, "request_uri is not supported")
        }

        if (clientId == null) {
            return reject(OAuthErrorCodes.INVALID_REQUEST, "client_id is required when using request_uri")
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
                registeredRedirect(clientId, parameters),
            ))

        if (entry.clientId != clientId) {
            return Resolution.Rejected(Failure(
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "client_id mismatch between pushed and authorization requests"),
                Failure.Reason.PAR_CLIENT_MISMATCH,
                registeredRedirect(clientId, parameters),
            ))
        }

        if (entry.authorizationRequest.dpopBinding == null) {
            return reject(OAuthErrorCodes.INVALID_REQUEST_URI, "Push a new authorization request")
        }
        // RFC 9126 §4. Only a bound request that fails current policy is retired here.
        // Successful requests remain pending until approval or denial.
        return when (val validation = revalidate(entry.authorizationRequest.requestForm)) {
            is AuthorizationRequestResult.Failure -> {
                pushedAuthorizationConfig.repository.consume(requestId, Clock.System.now())
                Resolution.Rejected(validation)
            }
            is AuthorizationRequestResult.Success ->
                Resolution.Pushed(entry.authorizationRequest.withPushedRequestId(requestId))
        }
    }

    private suspend fun registeredRedirect(
        clientId: String?,
        parameters: Map<String, List<String>>,
    ): Failure.RegisteredRedirect? {
        if (clientId == null || "request" in parameters) return null
        val supplied = parameters["redirect_uri"]?.singleOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val registered = pushedAuthorizationConfig?.registeredRedirectUriResolver?.resolve(clientId) ?: return null
        return if (registered.uri == supplied) Failure.RegisteredRedirect(registered.uri, registered.issuer) else null
    }

    private fun reject(code: String, description: String): Resolution.Rejected =
        Resolution.Rejected(Failure(OAuthError(code, description)))
}
