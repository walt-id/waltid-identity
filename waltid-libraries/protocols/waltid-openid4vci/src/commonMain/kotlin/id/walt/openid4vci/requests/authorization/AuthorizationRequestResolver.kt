package id.walt.openid4vci.requests.authorization

import id.walt.openid4vci.core.PushedAuthorizationConfig
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult.Failure
import id.walt.openid4vci.resolvers.RegisteredRedirectUri
import id.walt.openid4vci.responses.par.PushedAuthorizationResponse
import id.walt.openid4vci.validation.isValidParErrorCallback
import id.walt.openid4vci.validation.optionalSingle
import id.walt.openid4vci.validation.rejectDuplicate
import kotlinx.serialization.SerializationException
import kotlin.time.Clock

internal class AuthorizationRequestResolver(
    private val pushedAuthorizationConfig: PushedAuthorizationConfig?,
    private val revalidate: suspend (Map<String, List<String>>) -> AuthorizationRequestResult,
) {
    sealed interface Resolution {
        data object Direct : Resolution
        data class Pushed(val request: AuthorizationRequest) : Resolution
        data class Rejected(val failure: Failure) : Resolution
    }

    suspend fun resolve(parameters: Map<String, List<String>>): Resolution {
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

            return rejectedPar(
                Failure.Reason.PAR_REQUIRED, clientId, parameters, eligible = "request_uri" !in parameters,
            )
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
            ?: return rejectedPar(
                Failure.Reason.PAR_REQUEST_UNAVAILABLE, clientId, parameters, eligible = required,
            )

        if (entry.clientId != clientId) {
            return rejectedPar(
                Failure.Reason.PAR_CLIENT_MISMATCH, clientId, parameters, eligible = required,
            )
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

    private suspend fun rejectedPar(
        reason: Failure.Reason,
        clientId: String?,
        parameters: Map<String, List<String>>,
        eligible: Boolean,
    ): Resolution.Rejected {
        val error = reason.authorizationError()
        fun local() = Resolution.Rejected(Failure(error, reason))
        if (!eligible || clientId == null || "request" in parameters) return local()
        val state = parameters["state"]
        if (state != null && state.size != 1) return local()
        val supplied = parameters["redirect_uri"]?.singleOrNull()?.takeIf { it.isNotBlank() } ?: return local()
        val registered = registeredCallback(clientId, supplied) ?: return local()

        // Only a direct request has its own wallet state. A failed PAR reference proves no state.
        val pending = PendingAuthorizationError(
            reason, clientId, registered.uri, registered.issuer,
            directState = if (reason == Failure.Reason.PAR_REQUIRED) state?.single() else null,
        )
        return Resolution.Rejected(Failure(error, reason, pending))
    }

    suspend fun isStillRegistered(pending: PendingAuthorizationError): Boolean {
        val config = pushedAuthorizationConfig ?: return false
        if (!config.enforcePushedAuthorizationRequests()) return false
        return registeredCallback(pending.clientId, pending.callback)?.issuer == pending.issuer
    }

    private suspend fun registeredCallback(clientId: String, supplied: String): RegisteredRedirectUri? =
        pushedAuthorizationConfig?.registeredRedirectUriResolver?.resolve(clientId)
            ?.takeIf { it.uri == supplied && isValidParErrorCallback(it.uri) }

    private fun reject(code: String, description: String): Resolution.Rejected =
        Resolution.Rejected(Failure(OAuthError(code, description)))
}
