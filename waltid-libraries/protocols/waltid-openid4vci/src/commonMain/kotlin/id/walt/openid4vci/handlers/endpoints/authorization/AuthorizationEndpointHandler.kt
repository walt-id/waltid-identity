package id.walt.openid4vci.handlers.endpoints.authorization

import id.walt.openid4vci.Session
import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.requests.authorization.AuthorizationRequest
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult

/**
 * Simplified authorize endpoint handler contract shared across provider implementations.
 *
 * Handlers should only return failure or something similar when the flow must abort.
 * When a handler does not apply to the incoming request it should let the dispatcher offer the request to the next handler.
 */
interface AuthorizationEndpointHandler {
    suspend fun handleAuthorizationEndpointRequest(
        authorizationRequest: AuthorizationRequest,
        session: Session,
    ): AuthorizationResponseResult

    /** Handles a validated request with the DPoP state supplied separately from its model. */
    suspend fun handleAuthorizationEndpointRequest(
        authorizationRequest: AuthorizationRequest,
        session: Session,
        dpopBinding: DPoPBinding?,
    ): AuthorizationResponseResult = handleAuthorizationEndpointRequest(authorizationRequest, session)
}
