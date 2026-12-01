package id.walt.openid4vci.requests.authorization

import id.walt.openid4vci.clientauth.AuthenticatedClient
import id.walt.openid4vci.dpop.DPoPBinding

/** Keeps the verified binding through request updates before authorization or persistence. */
internal class AuthorizationRequestWithDpopBinding(
    val request: AuthorizationRequest,
    override val dpopBinding: DPoPBinding,
) : AuthorizationRequest by request {
    override fun markResponseTypeHandled(responseType: String): AuthorizationRequest =
        withRequest(request.markResponseTypeHandled(responseType))

    override fun grantScopes(scopes: Collection<String>): AuthorizationRequest =
        withRequest(request.grantScopes(scopes))

    override fun grantAudience(audience: Collection<String>): AuthorizationRequest =
        withRequest(request.grantAudience(audience))

    override fun withIssuer(issClaim: String?): AuthorizationRequest =
        withRequest(request.withIssuer(issClaim))

    override fun withRedirectUri(uri: String?): AuthorizationRequest =
        withRequest(request.withRedirectUri(uri))

    override fun withAuthenticatedClient(authenticatedClient: AuthenticatedClient?): AuthorizationRequest =
        withRequest(request.withAuthenticatedClient(authenticatedClient))

    override fun withDpopBinding(dpopBinding: DPoPBinding): AuthorizationRequest =
        AuthorizationRequestWithDpopBinding(request, dpopBinding)

    private fun withRequest(updated: AuthorizationRequest): AuthorizationRequest =
        AuthorizationRequestWithDpopBinding(updated.originalRequest(), dpopBinding)
}

/**
 * Returns the underlying model for inspection of custom fields.
 * Forward the received request when delegating so its validated DPoP binding stays attached.
 */
fun AuthorizationRequest.originalRequest(): AuthorizationRequest =
    (this as? AuthorizationRequestWithDpopBinding)?.request ?: this
