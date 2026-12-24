package id.walt.openid4vci.requests.authorization

import id.walt.openid4vci.clientauth.AuthenticatedClient
import id.walt.openid4vci.dpop.DPoPBinding

/** Keeps server-validated bindings attached while updating the underlying request. */
internal class AuthorizationRequestWithBindings(
    val request: AuthorizationRequest,
    override val dpopBinding: DPoPBinding? = request.dpopBinding,
    override val pushedRequestId: String? = request.pushedRequestId,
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
        AuthorizationRequestWithBindings(request, dpopBinding, pushedRequestId)

    private fun withRequest(updated: AuthorizationRequest): AuthorizationRequest =
        AuthorizationRequestWithBindings(updated.originalRequest(), dpopBinding, pushedRequestId)
}

/**
 * Returns the underlying model for inspection of custom fields.
 * Forward the received request when delegating so its validated DPoP binding and PAR ID stay attached.
 */
fun AuthorizationRequest.originalRequest(): AuthorizationRequest =
    (this as? AuthorizationRequestWithBindings)?.request ?: this

internal fun AuthorizationRequest.withPushedRequestId(requestId: String): AuthorizationRequest =
    when (this) {
        is DefaultAuthorizationRequest -> copy(pushedRequestId = requestId)
        else -> AuthorizationRequestWithBindings(originalRequest(), dpopBinding, requestId)
    }
