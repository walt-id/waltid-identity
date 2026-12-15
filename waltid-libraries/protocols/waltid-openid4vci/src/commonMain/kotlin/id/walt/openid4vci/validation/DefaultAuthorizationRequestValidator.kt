package id.walt.openid4vci.validation

import id.walt.openid4vci.DefaultClient
import id.walt.openid4vci.ResponseMode
import id.walt.openid4vci.ResponseType
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.authorization.DefaultAuthorizationRequest
import id.walt.openid4vci.resolvers.RegisteredRedirectUriResolver
import kotlinx.serialization.SerializationException
import kotlin.jvm.JvmOverloads

class DefaultAuthorizationRequestValidator(
    private val issuerStateValidator: IssuerStateValidator? = null,
    private val registeredRedirectUriResolver: RegisteredRedirectUriResolver?,
) : AuthorizationRequestValidator {

    @JvmOverloads
    constructor(issuerStateValidator: IssuerStateValidator? = null) : this(issuerStateValidator, null)

    internal fun withIssuerStateValidator(validator: IssuerStateValidator) =
        DefaultAuthorizationRequestValidator(validator, registeredRedirectUriResolver)

    override fun resolveRegisteredRedirectUri(clientId: String): String? =
        registeredRedirectUriResolver?.resolve(clientId)

    override fun validate(parameters: Map<String, List<String>>): AuthorizationRequestResult {
        return try {
            parameters.rejectDuplicateParameters()

            // RFC6749 §4.1.1: client_id and response_type are required and must be single-valued.
            val clientId = parameters.requireSingle("client_id")
            val responseTypeRaw = parameters.requireSingle("response_type")

            // RFC6749 §4.1.1: response_type is space-delimited; this implementation only supports "code".
            val responseTypes = responseTypeRaw
                .split(" ")
                .mapNotNull { it.trim().takeIf(String::isNotEmpty) }

            if (responseTypes.isEmpty() || responseTypes.any { it != ResponseType.CODE.value }) {
                return AuthorizationRequestResult.Failure(
                    OAuthError(
                        error = id.walt.openid4vci.errors.OAuthErrorCodes.UNSUPPORTED_RESPONSE_TYPE,
                        description = "Only response_type=code is supported",
                    ),
                )
            }

            // RFC6749 §4.1.1: redirect_uri is optional but, if supplied, must not repeat.
            parameters.rejectDuplicate("redirect_uri")
            val redirect = parameters.optionalSingle("redirect_uri")

            // RFC6749 §4.1.1: state is optional, but if provided must be single-valued.
            val state = parameters.optionalSingle("state")
            // issuer_state is issuer-defined correlation data; validate only if a hook is configured.
            val issuerState = parameters.optionalSingle("issuer_state")

            val client = DefaultClient(
                id = clientId,
                redirectUris = listOfNotNull(redirect),
                grantTypes = setOf("authorization_code"),
                responseTypes = setOf(ResponseType.CODE.value),
            )

            // RFC6749 §3.3 and §4.1.1: scope is optional; if present, space-delimited and case-sensitive.
            val requestedScopes = parameters.optionalAll("scope").toSet()
            val authorizationDetails = parameters.optionalAuthorizationDetails()

            val request = DefaultAuthorizationRequest(
                client = client,
                responseTypes = responseTypes.toMutableSet(),
                requestedScopes = requestedScopes.toMutableSet(),
                redirectUri = redirect,
                state = state,
                issuerState = issuerState,
                responseMode = ResponseMode.QUERY,
                defaultResponseMode = ResponseMode.QUERY,
                requestForm = parameters.toMutableMap(),
                authorizationDetails = authorizationDetails,
            )

            issuerState?.let { value ->
                issuerStateValidator?.validate(value, request)?.let { error ->
                    return AuthorizationRequestResult.Failure(error)
                }
            }

            AuthorizationRequestResult.Success(request)
        } catch (e: SerializationException) {
            AuthorizationRequestResult.Failure(
                OAuthError(
                    error = id.walt.openid4vci.errors.OAuthErrorCodes.INVALID_REQUEST,
                    description = e.message,
                ),
            )
        }
    }
}
