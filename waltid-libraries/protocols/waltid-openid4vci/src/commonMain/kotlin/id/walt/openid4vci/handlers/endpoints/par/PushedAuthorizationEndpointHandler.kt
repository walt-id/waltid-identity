package id.walt.openid4vci.handlers.endpoints.par

import id.walt.openid4vci.requests.authorization.AuthorizationRequest
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult

/**
 * PAR endpoint handler contract.
 */
interface PushedAuthorizationEndpointHandler {
    /** Forward the received request when delegating so its authenticated client and DPoP binding stay attached. */
    suspend fun handlePushedAuthorizationEndpointRequest(
        authorizationRequest: AuthorizationRequest,
    ): PushedAuthorizationResponseResult
}
