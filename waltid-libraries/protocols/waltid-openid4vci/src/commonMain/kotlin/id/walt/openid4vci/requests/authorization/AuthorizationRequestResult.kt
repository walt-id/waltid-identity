package id.walt.openid4vci.requests.authorization

import id.walt.openid4vci.errors.OAuthError

sealed class AuthorizationRequestResult {
    data class Success(val request: AuthorizationRequest) : AuthorizationRequestResult()

    @OptIn(ExperimentalVersionOverloading::class)
    data class Failure(
        val error: OAuthError,
        @IntroducedAt("2") val reason: Reason = Reason.OTHER,
        @IntroducedAt("2") internal val redirect: VerifiedRedirectUri? = null,
    ) : AuthorizationRequestResult() {
        /** The reason is internal to the issuer and is never part of the OAuth response. */
        enum class Reason {
            PAR_REQUIRED,
            PAR_REQUEST_UNAVAILABLE,
            PAR_CLIENT_MISMATCH,
            OTHER,
        }

        /** A registered destination validated against the rejected authorization request. */
        class VerifiedRedirectUri internal constructor(
            internal val uri: String,
            internal val issuer: String,
        )
    }

    fun isSuccess(): Boolean = this is Success
}
