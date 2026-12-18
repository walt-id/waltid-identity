package id.walt.openid4vci.requests.authorization

import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult.Failure.Reason
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.errors.OAuthError
import kotlinx.serialization.Serializable

/**
 * A terminal rejection awaiting user authentication. Store only on the issuer, never in the browser.
 * Contains neither an authorization request nor a PAR handle and cannot be exchanged for a grant.
 */
@Serializable
class PendingAuthorizationError internal constructor(
    private val reason: Reason,
    internal val clientId: String,
    internal val callback: String,
    val issuer: String,
    private val directState: String?,
) {
    internal val error: OAuthError get() = reason.authorizationError()
    internal val walletState: String? get() = directState.takeIf { reason == Reason.PAR_REQUIRED }
}

internal fun Reason.authorizationError(): OAuthError = when (this) {
    Reason.PAR_REQUIRED -> OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Pushed authorization requests are required")
    Reason.PAR_REQUEST_UNAVAILABLE ->
        OAuthError(OAuthErrorCodes.INVALID_REQUEST_URI, "request_uri is invalid, expired, or already consumed")
    Reason.PAR_CLIENT_MISMATCH ->
        OAuthError(OAuthErrorCodes.INVALID_REQUEST, "client_id mismatch between pushed and authorization requests")
    Reason.OTHER -> error("Only PAR rejections can initiate an error login")
}
