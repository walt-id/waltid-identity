package id.walt.openid4vci.core

import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.repository.par.PARRepository
import id.walt.openid4vci.requests.authorization.AuthorizationRequest
import kotlin.time.Clock

/** Claim a previously accepted pushed request on approval or denial. Direct requests have no PAR to claim. */
suspend fun consumePushedAuthorization(request: AuthorizationRequest, repository: PARRepository?): OAuthError? {
    val id = request.pushedRequestId ?: return null
    val record = repository?.consume(id, Clock.System.now())
    return if (record != null && record.authorizationRequest.id == request.id && record.clientId == request.client.id) {
        null
    } else {
        OAuthError(OAuthErrorCodes.INVALID_REQUEST_URI, "request_uri is no longer available")
    }
}
