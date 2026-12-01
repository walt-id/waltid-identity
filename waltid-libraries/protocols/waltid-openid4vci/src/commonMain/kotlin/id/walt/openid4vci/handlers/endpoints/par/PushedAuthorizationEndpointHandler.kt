package id.walt.openid4vci.handlers.endpoints.par

import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.requests.authorization.AuthorizationRequest
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult

/**
 * PAR endpoint handler contract.
 */
interface PushedAuthorizationEndpointHandler {
    suspend fun handlePushedAuthorizationEndpointRequest(
        authorizationRequest: AuthorizationRequest,
        clientAuthentication: Map<String, String> = emptyMap(),
    ): PushedAuthorizationResponseResult

    /** Handles a validated request with the DPoP state supplied separately from its model. */
    suspend fun handlePushedAuthorizationEndpointRequest(
        authorizationRequest: AuthorizationRequest,
        clientAuthentication: Map<String, String>,
        dpopBinding: DPoPBinding?,
    ): PushedAuthorizationResponseResult = handlePushedAuthorizationEndpointRequest(authorizationRequest, clientAuthentication)
}
