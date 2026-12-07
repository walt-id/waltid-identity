package id.waltid.openid4vci.wallet.authorization

import id.waltid.openid4vci.wallet.oauth.StateManager
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.decodeURLQueryComponent

private val log = KotlinLogging.logger {}

/**
 * Parses OAuth 2.0 authorization responses.
 * Implements authorization response handling as per RFC 6749.
 */
object AuthorizationResponseParser {

    /**
     * Represents a successful authorization response
     */
    data class AuthorizationResponse(
        val code: String,
        val state: String,
    )

    /**
     * Represents an authorization error response
     */
    data class AuthorizationError(
        val error: String,
        val errorDescription: String? = null,
        val errorUri: String? = null,
        val state: String? = null,
    )

    /**
     * Parses an authorization response from a redirect URI
     * 
     * @param redirectUri The full redirect URI with query parameters
     * @param expectedState The expected state value for CSRF validation
     * @return AuthorizationResponse on success
     * @throws IllegalArgumentException on parsing errors or state mismatch
     * @throws AuthorizationErrorException if the response contains an error
     */
    fun parseAuthorizationResponse(
        redirectUri: String,
        expectedState: String,
    ): AuthorizationResponse = parseAuthorizationResponse(
        redirectUri = redirectUri,
        expectedState = expectedState,
        expectedRedirectUri = null,
    )

    /**
     * Parses an authorization response and binds it to the registered redirect target.
     */
    fun parseAuthorizationResponse(
        redirectUri: String,
        expectedState: String,
        expectedRedirectUri: String?,
    ): AuthorizationResponse = parseAuthorizationResponse(
        redirectUri = redirectUri,
        expectedState = expectedState,
        expectedRedirectUri = expectedRedirectUri,
        expectedIssuer = null,
        requireIssuer = false,
    )

    /**
     * Parses an authorization response and validates RFC 9207 issuer identification when present.
     *
     * Compare [expectedIssuer] exactly with the decoded response issuer. Set [requireIssuer] when
     * the server advertises issuer identification or several servers share this redirect.
     * Unrecognized extensions are ignored. Registered query parameters must still match.
     */
    fun parseAuthorizationResponse(
        redirectUri: String,
        expectedState: String,
        expectedRedirectUri: String?,
        expectedIssuer: String?,
        requireIssuer: Boolean,
    ): AuthorizationResponse {
        require(redirectUri.isNotBlank()) { "Redirect URI cannot be blank" }
        require(expectedState.isNotBlank()) { "Expected state cannot be blank" }

        val parameters = query(redirectUri)
        expectedRedirectUri?.let { expected ->
            val fixed = registeredParameters(expected)
            require(redirectUri.substringBefore('?') == expected.substringBefore('?') &&
                fixed.all { (name, values) -> parameters[name] == values }) {
                "Authorization callback redirect URI does not match the issuance session"
            }
        }
        require(parameters.keys.none { it in otherResponseTypes }) {
            "Expected an authorization code response"
        }
        for (name in responseParameters) {
            require(parameters[name].orEmpty().size <= 1) {
                "Authorization callback contains duplicate '$name' parameters"
            }
        }

        val state = parameters["state"]?.single()
            ?: throw IllegalArgumentException("Authorization response missing 'state' parameter")
        if (!StateManager.validateState(expectedState, state)) {
            throw IllegalArgumentException("State validation failed")
        }

        val issuer = parameters["iss"]?.single()
        require(!requireIssuer || issuer != null) {
            "Authorization response missing required 'iss' parameter"
        }
        if (issuer != null) {
            val expected = requireNotNull(expectedIssuer) {
                "Authorization response contains 'iss' but no expected issuer is configured"
            }
            require(issuer == expected) {
                "Authorization response issuer does not match the issuance session"
            }
        }

        val error = parameters["error"]?.single()
        if (error != null) {
            require(error.isNotBlank() && "code" !in parameters) { "Ambiguous authorization error" }
            throw AuthorizationErrorException(AuthorizationError(
                error, parameters["error_description"]?.single(), parameters["error_uri"]?.single(), state,
            ))
        }
        val code = parameters["code"]?.single()
        require(!code.isNullOrBlank() && "error_description" !in parameters && "error_uri" !in parameters) {
            "Expected a nonblank authorization code without error parameters"
        }
        log.debug { "Successfully parsed authorization response" }
        return AuthorizationResponse(code = code, state = state)
    }

    /** Check the registered target before opening the browser. OAuth response names cannot be fixed parameters. */
    fun validateRedirectUri(redirectUri: String) {
        registeredParameters(redirectUri)
    }

    private val responseParameters = setOf("code", "state", "error", "error_description", "error_uri", "iss")
    private val otherResponseTypes = setOf("access_token", "id_token", "refresh_token", "token_type", "response")
    private val scheme = Regex("[A-Za-z][A-Za-z0-9+.-]*")

    private fun registeredParameters(uri: String) = query(uri).also { fixed ->
        require(fixed.keys.none { it in responseParameters || it in otherResponseTypes }) {
            "Registered redirect contains OAuth response parameters"
        }
    }

    // Preserve case-sensitive OAuth names and every occurrence, including a bare second state.
    // URL normalization can turn a native single-slash redirect into a different authority.
    private fun query(uri: String): Map<String, List<String>> {
        require(scheme.matches(uri.substringBefore(':', "")) && '#' !in uri &&
            uri.none { it.isWhitespace() || it.isISOControl() || it == '\\' }) {
            "Expected an absolute authorization callback URI without a fragment"
        }
        fun decode(value: String) = try {
            value.decodeURLQueryComponent(plusIsSpace = true)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid authorization callback query encoding")
        }
        return uri.substringAfter('?', "").split('&').filter(String::isNotEmpty).groupBy(
            { decode(it.substringBefore('=')) }, { decode(it.substringAfter('=', "")) },
        )
    }

    /**
     * Exception thrown when authorization response contains an error
     */
    class AuthorizationErrorException(val authError: AuthorizationError) :
        Exception("Authorization failed: ${authError.error}")
}
