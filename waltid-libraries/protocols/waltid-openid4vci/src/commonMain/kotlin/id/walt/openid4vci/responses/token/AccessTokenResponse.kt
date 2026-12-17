package id.walt.openid4vci.responses.token

import id.walt.openid4vci.responses.OpenId4VciResponseHeaders
import id.walt.openid4vci.core.TOKEN_TYPE_BEARER
import id.walt.openid4vci.clientauth.attestation.VerifiedClientAttestation
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import id.walt.openid4vci.requests.token.AccessTokenRequest
import kotlinx.serialization.json.add
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

data class AccessTokenResponse(
    val tokenType: String = TOKEN_TYPE_BEARER,
    val accessToken: String,
    val expiresIn: Long? = null,
    val refreshToken: String? = null,
    val scope: String? = null,
    val extra: Map<String, Any?> = emptyMap(),
) {
    init {
        require(extra.keys.none { it in STANDARD_RESPONSE_PARAMETERS }) {
            "extra must not override standard token response fields"
        }
    }

    private companion object {
        val STANDARD_RESPONSE_PARAMETERS = setOf(
            "access_token",
            "token_type",
            "expires_in",
            "refresh_token",
            "scope",
        )
    }
}

data class TokenResponseOptions(
    val authorizationDetails: List<AuthorizationDetail> = emptyList(),
    val authorizationDetailsResolver: (suspend (AccessTokenRequest) -> List<AuthorizationDetail>)? = null,
    /** Called by grant handlers after validation and before signing or storing tokens. */
    val credentialAuthorizationResolver: (suspend (AccessTokenRequest, List<AuthorizationDetail>?) -> TokenCredentialAuthorization)? = null,
) {
    suspend fun resolveAuthorizationDetails(request: AccessTokenRequest): List<AuthorizationDetail> =
        authorizationDetailsResolver?.invoke(request) ?: authorizationDetails
}

fun AccessTokenResponse.withAuthorizationDetails(
    authorizationDetails: List<AuthorizationDetail>,
): AccessTokenResponse {
    if (authorizationDetails.isEmpty()) {
        return this
    }

    val authorizationDetailsJson = buildJsonArray {
        authorizationDetails.forEach { detail ->
            add(
                buildJsonObject {
                    put("type", detail.type)
                    put("credential_configuration_id", detail.credentialConfigurationId)
                    detail.credentialIdentifiers?.let { credentialIdentifiers ->
                        putJsonArray("credential_identifiers") {
                            credentialIdentifiers.forEach { add(it) }
                        }
                    }
                    detail.claims?.let { put("claims", it) }
                }
            )
        }
    }

    return copy(extra = extra + ("authorization_details" to authorizationDetailsJson))
}

suspend fun AccessTokenResponse.withOptions(
    options: TokenResponseOptions,
    request: AccessTokenRequest,
): AccessTokenResponse =
    withAuthorizationDetails(options.resolveAuthorizationDetails(request))

/** Grant-specific information for the embedding issuer. OAuth clients receive the standard error. */
interface TokenGrantFailure

sealed class AccessTokenResponseResult {
    data class Success(
        val request: AccessTokenRequest,
        val response: AccessTokenResponse,
        val credentialAuthorization: TokenCredentialAuthorization? = null,
        /**
         * The client attestation the issued access token carries: the one presented at the original grant, also
         * after a refresh that presented a renewed one. Null when the token carries none.
         */
        val clientAttestation: VerifiedClientAttestation? = null,
    ) : AccessTokenResponseResult()

    data class Failure(
        val request: AccessTokenRequest,
        val error: OAuthError,
        /** Library outcome for the embedding issuer. HTTP responses serialize [error]. */
        val grantFailure: TokenGrantFailure? = null,
    ) : AccessTokenResponseResult()

    fun isSuccess(): Boolean = this is Success
}

data class AccessTokenResponseHttp(
    val status: Int,
    val payload: Map<String, JsonElement>,
    val headers: Map<String, String> = OpenId4VciResponseHeaders.NO_STORE_WITH_PRAGMA,
)
