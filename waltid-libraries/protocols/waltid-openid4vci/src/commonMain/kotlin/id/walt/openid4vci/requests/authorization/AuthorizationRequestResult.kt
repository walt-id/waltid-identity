package id.walt.openid4vci.requests.authorization

import id.walt.openid4vci.errors.OAuthError
import kotlin.jvm.JvmOverloads

sealed class AuthorizationRequestResult {
    data class Success(val request: AuthorizationRequest) : AuthorizationRequestResult()
    data class Failure @JvmOverloads constructor(
        val error: OAuthError,
        val reason: Reason = Reason.OTHER,
        internal val redirect: RegisteredRedirect? = null,
    ) : AuthorizationRequestResult() {
        /** The reason is internal to the issuer and is never part of the OAuth response. */
        enum class Reason {
            PAR_REQUIRED,
            PAR_REQUEST_UNAVAILABLE,
            PAR_CLIENT_MISMATCH,
            OTHER,
        }

        /** A registered destination validated against the rejected authorization request. */
        class RegisteredRedirect internal constructor(
            internal val uri: String,
            internal val issuer: String?,
        )
    }

    fun isSuccess(): Boolean = this is Success
}
