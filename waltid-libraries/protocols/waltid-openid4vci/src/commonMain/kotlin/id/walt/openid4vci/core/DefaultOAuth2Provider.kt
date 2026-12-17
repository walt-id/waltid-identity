package id.walt.openid4vci.core

import id.walt.errors.ClientRequestException
import id.walt.openid4vci.errors.clientErrorDescription
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.exportPublicJwk
import id.walt.openid4vci.attestation.*
import id.walt.openid4vci.clientauth.attestation.verifiedClientAttestation
import id.walt.openid4vci.clientauth.attestation.verifiedClientAuthentication
import id.walt.openid4vci.proofs.VerifiedCredentialProof
import id.walt.openid4vci.responses.OpenId4VciResponseHeaders
import id.walt.certificate.x509.X509Certificate
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.ResponseMode
import id.walt.openid4vci.Session
import id.walt.openid4vci.ResponseType
import id.walt.openid4vci.pkce.PkceAuthorizationResult
import id.walt.openid4vci.pkce.PkceService
import id.walt.openid4vci.clientauth.AuthenticatedClient
import id.walt.openid4vci.clientauth.ClientAuthenticationContext
import id.walt.openid4vci.clientauth.ClientAuthenticationEndpoint
import id.walt.openid4vci.clientauth.ClientAuthenticationMethods
import id.walt.openid4vci.clientauth.ClientAuthenticationResult
import id.walt.openid4vci.clientauth.ClientAuthenticationService
import id.walt.openid4vci.clientauth.ClientAuthenticationServiceResolution
import id.walt.openid4vci.clientauth.isAnonymousPreAuthorizedCodeTokenRequest
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.openid4vci.dpop.DPoPKeyBindingException
import id.walt.openid4vci.dpop.DPoPReplayUnavailableException
import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.dpop.DPoPConstants
import id.walt.openid4vci.dpop.DPoPProofVerificationRequest
import id.walt.openid4vci.dpop.VerifiedDPoPProof
import id.walt.openid4vci.deferred.*
import id.walt.openid4vci.requests.credential.*
import id.walt.openid4vci.requests.credential.encryption.CredentialResponseEncryptionParameters
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.errors.CredentialErrorCodes
import id.walt.openid4vci.errors.CredentialProtocolException
import id.walt.openid4vci.errors.NotificationError
import id.walt.openid4vci.errors.NotificationErrorCodes
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.platform.urlEncode
import id.walt.openid4vci.requests.authorization.AuthorizationRequest
import id.walt.openid4vci.requests.authorization.withPushedRequestId
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.authorization.AuthorizationRequestWithBindings
import id.walt.openid4vci.requests.authorization.originalRequest
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.requests.token.AccessTokenRequest
import id.walt.openid4vci.requests.token.AccessTokenRequestResult
import id.walt.openid4vci.requests.credential.CredentialRequest
import id.walt.openid4vci.requests.credential.encryption.CredentialRequestEncryptionNotSupported
import id.walt.openid4vci.responses.authorization.AuthorizationResponse
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseHttp
import id.walt.openid4vci.responses.par.PushedAuthorizationResponse
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseHttp
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult
import id.walt.openid4vci.responses.token.AccessTokenResponse
import id.walt.openid4vci.responses.token.AccessTokenResponseHttp
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.responses.token.TokenResponseOptions
import id.walt.openid4vci.responses.token.InvalidTokenCredentialAuthorization
import id.walt.openid4vci.responses.token.withAuthorizationDetails
import id.walt.openid4vci.responses.token.withOptions
import id.walt.openid4vci.responses.credential.CredentialAttestationEvidence
import id.walt.openid4vci.responses.credential.attestationEvidence
import id.walt.openid4vci.responses.credential.CredentialResponse
import id.walt.openid4vci.responses.credential.CredentialResponseBody
import id.walt.openid4vci.responses.credential.CredentialResponseHttp
import id.walt.openid4vci.responses.credential.CredentialResponseResult
import id.walt.openid4vci.responses.credential.toJsonObject
import id.walt.openid4vci.responses.protectedResourceOAuthErrorHttp
import id.walt.openid4vci.requests.credential.CredentialRequestResult
import id.walt.openid4vci.requests.notification.NotificationRequestResult
import id.walt.openid4vci.requests.notification.NotificationRequestValidationResult
import id.walt.openid4vci.requests.notification.NotificationRequest
import id.walt.openid4vci.requests.notification.IssuedCredentialNotification
import id.walt.openid4vci.requests.notification.IssuedCredentialNotificationChange
import id.walt.openid4vci.responses.notification.NotificationResponseHttp
import id.walt.openid4vci.responses.notification.NotificationResponseResult
import id.walt.openid4vci.responses.notification.notificationErrorHttp
import id.walt.openid4vci.responses.notification.notificationOAuthErrorHttp
import id.walt.openid4vci.responses.notification.notificationSuccessHttp
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.metadata.issuer.CredentialDisplay
import id.walt.mdoc.dataelement.json.JsonObjectToCborMappingConfig as LegacyMdocJsonObjectToCborMappingConfig
import id.walt.openid4vci.proofs.CredentialProofValidationContext
import id.walt.openid4vci.proofs.CredentialProofValidationException
import id.walt.openid4vci.proofs.VerifiedCredentialBinding
import id.walt.openid4vci.proofs.CredentialProofServiceException
import id.walt.openid4vci.proofs.invalidCredentialProof
import id.walt.openid4vci.proofs.validateCredentialProofRequest
import id.walt.openid4vci.proofs.validateCredentialProofResult
import id.walt.crypto.keys.Key
import id.walt.openid4vci.handlers.endpoints.credential.Crypto2CredentialEndpointHandler
import id.walt.openid4vci.handlers.endpoints.credential.Crypto2CredentialSigningKey
import id.walt.openid4vci.handlers.endpoints.credential.CredentialIssuanceBatch
import id.walt.openid4vci.handlers.endpoints.credential.CredentialIssuanceInputProvider
import id.walt.openid4vci.handlers.endpoints.credential.CredentialEndpointHandler
import id.walt.openid4vci.tokens.access.AccessTokenAuthorizationScheme
import id.walt.openid4vci.tokens.access.ProtectedResourceAccessTokenContext
import id.walt.openid4vci.tokens.access.dpopJwkThumbprint
import id.walt.openid4vci.tokens.jwt.JwtPayloadClaims
import id.walt.sdjwt.SDMap
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Clock
import kotlin.time.Instant


/**
 * Default implementation of [OAuth2Provider] that handles validators and handler registries.
 *
 * Keeping this class clean ensures that composition/config tests can stub collaborators without
 * pulling HTTP frameworks into the mix.
 *
 * Thread-safety: the provider stores the immutable [OAuth2ProviderConfig] and does not mutate handler registries
 * after `buildProvider` completes. Supplied validators/handlers/repositories must therefore be
 * concurrency-safe; the bundled in-memory repositories use synchronization so a single provider
 * instance can serve concurrent requests safely.
 *
 * Constructors are public so advanced consumers can bypass [buildOAuth2Provider] and wire handlers manually,
 * but typical callers should prefer [buildOAuth2Provider] which registers the default handlers.
 */
class DefaultOAuth2Provider(
    val config: OAuth2ProviderConfig,
    private val pkceService: PkceService = PkceService(config.pkceServiceConfig),
) : OAuth2Provider {
    private val deferredAttestationLifetimeValidator = DeferredAttestationLifetimeValidator()
    private val attestationStatusValidator = AttestationStatusValidator(config.attestationStatusResolver)

    override suspend fun createAuthorizationRequest(parameters: Map<String, List<String>>): AuthorizationRequestResult =
        when (val resolution = resolveAuthorizationParameters(parameters)) {
            is AuthorizationParameterResolution.Direct ->
                when (val validation = validateAuthorizationParameters(resolution.parameters)) {
                    is AuthorizationRequestResult.Failure -> validation
                    is AuthorizationRequestResult.Success ->
                        bindAuthorizationRequestToDPoP(validation.request, resolution.parameters)
                }

            is AuthorizationParameterResolution.Pushed -> {
                // RFC 9126 section 4: policy may have changed since the request was pushed.
                when (val validation = validateAuthorizationParameters(resolution.request.requestForm)) {
                    is AuthorizationRequestResult.Failure -> {
                        config.pushedAuthorizationConfig!!.repository.consume(resolution.requestId, Clock.System.now())
                        validation
                    }
                    is AuthorizationRequestResult.Success -> AuthorizationRequestResult.Success(
                        resolution.request.withPushedRequestId(resolution.requestId)
                    )
                }
            }

            is AuthorizationParameterResolution.Failure ->
                AuthorizationRequestResult.Failure(resolution.error)
        }

    private suspend fun validateAuthorizationParameters(parameters: Map<String, List<String>>): AuthorizationRequestResult =
        when (val result = config.authorizationRequestValidator.validate(parameters)) {
            is AuthorizationRequestResult.Failure -> result
            is AuthorizationRequestResult.Success -> validatePkce(result.request)
                ?.let { AuthorizationRequestResult.Failure(it) } ?: result
        }

    private suspend fun validatePkce(request: AuthorizationRequest): OAuthError? {
        if (ResponseType.CODE.value !in request.responseTypes) return null
        return when (val result = pkceService.validateAuthorizationRequest(request.requestForm)) {
            is PkceAuthorizationResult.Success -> null
            is PkceAuthorizationResult.Failure -> result.error
        }
    }

    override suspend fun createAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
        session: Session
    ): AuthorizationResponseResult {
        validatePkce(authorizationRequest)?.let { return AuthorizationResponseResult.Failure(it) }
        consumePushedAuthorization(authorizationRequest, config.pushedAuthorizationConfig?.repository)?.let {
            return AuthorizationResponseResult.Failure(it)
        }
        val responses = mutableListOf<AuthorizationResponseResult>()
        for (handler in config.authorizationEndpointHandlers) {
            responses += handler.handleAuthorizationEndpointRequest(authorizationRequest, session)
        }

        val success = responses.filterIsInstance<AuthorizationResponseResult.Success>().firstOrNull()
        if (success != null) {
            return success
        }

        val failure = responses.filterIsInstance<AuthorizationResponseResult.Failure>().firstOrNull()
        return failure ?: AuthorizationResponseResult.Failure(
            OAuthError(
                error = OAuthErrorCodes.UNSUPPORTED_RESPONSE_TYPE,
                description = authorizationRequest.responseTypes.joinToString(" ")
                    .ifBlank { "No authorize handler could handle the requested response type." },
            ),
        )
    }

    override fun writeAuthorizationError(error: OAuthError): AuthorizationResponseHttp =
        AuthorizationResponseHttp(
            status = 400,
            redirectUri = null,
            headers = error.responseHeaders + OpenId4VciResponseHeaders.NO_STORE_WITH_PRAGMA +
                    ("Content-Type" to "application/json"),
            body = JsonObject(oauthErrorPayload(error)).toString(),
        )

    override fun writeAuthorizationError(
        authorizationRequest: AuthorizationRequest,
        error: OAuthError
    ): AuthorizationResponseHttp {
        val baseRedirect = authorizationRequest.redirectUri
            ?: authorizationRequest.client.redirectUris.firstOrNull()

        return if (baseRedirect != null) {
            val parameters = buildMap {
                put("error", error.error)
                error.description?.let { put("error_description", it) }
                authorizationRequest.state?.let { put("state", it) }
                authorizationRequest.issClaim?.let { put("iss", it) }
            }
            val location = appendParams(baseRedirect, parameters)
            val headers = mutableMapOf("Location" to location)
            AuthorizationResponseHttp(
                status = 302,
                redirectUri = location,
                parameters = parameters,
                headers = headers,
            )
        } else {
            writeAuthorizationError(error)
        }
    }

    override fun writeAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
        response: AuthorizationResponse
    ): AuthorizationResponseHttp {
        val params = buildMap {
            put("code", response.code)
            response.state?.let { put("state", it) }
            authorizationRequest.issClaim?.let { put("iss", it) }
            putAll(response.extraParameters)
        }

        val location = when (response.responseMode) {
            ResponseMode.QUERY -> appendParams(response.redirectUri, params)
            ResponseMode.FRAGMENT -> appendFragment(response.redirectUri, params)
        }

        val headers = response.headers.toMutableMap().apply { this["Location"] = location }
        return AuthorizationResponseHttp(
            status = 302,
            redirectUri = location,
            parameters = params,
            headers = headers,
        )
    }

    override suspend fun createPushedAuthorizationRequest(
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>>,
        parEndpointUri: String?,
    ): AuthorizationRequestResult {
        val authenticatedClient = when (
            val authResult = authenticateClient(
                endpoint = ClientAuthenticationEndpoint.PUSHED_AUTHORIZATION,
                parameters = parameters,
                headers = headers,
            )
        ) {
            is ClientAuthenticationResult.Authenticated -> authResult.client
            is ClientAuthenticationResult.Failure -> return AuthorizationRequestResult.Failure(authResult.error)
            ClientAuthenticationResult.Unauthenticated -> null
        }

        val effectiveParameters = when (
            val resolution = parameters.withAuthenticatedClientId(authenticatedClient)
        ) {
            is ClientIdParameterResolution.Success -> resolution.parameters
            is ClientIdParameterResolution.Failure -> return AuthorizationRequestResult.Failure(resolution.error)
        }

        if (effectiveParameters["request_uri"].orEmpty().any { it.isNotBlank() }) {
            return AuthorizationRequestResult.Failure(
                OAuthError(
                    error = OAuthErrorCodes.INVALID_REQUEST,
                    description = "request_uri is not allowed at the pushed authorization request endpoint",
                )
            )
        }

        val request = when (val result = validateAuthorizationParameters(effectiveParameters)) {
            is AuthorizationRequestResult.Success -> result.request
            is AuthorizationRequestResult.Failure -> return result
        }
        validateParRedirectUri(effectiveParameters)?.let { return AuthorizationRequestResult.Failure(it) }
        return bindAuthorizationRequestToDPoP(
            request = request.withAuthenticatedClient(authenticatedClient),
            parameters = effectiveParameters,
            headers = headers,
            parEndpointUri = parEndpointUri,
        )
    }

    // FAPI 2.0 §5.3.2.2 requires the client to include redirect_uri at PAR.
    private fun validateParRedirectUri(parameters: Map<String, List<String>>): OAuthError? =
        if (parameters["redirect_uri"]?.singleOrNull().isNullOrBlank()) {
            OAuthError(OAuthErrorCodes.INVALID_REQUEST, "PAR requires exactly one nonblank redirect_uri")
        } else null

    private suspend fun bindAuthorizationRequestToDPoP(
        request: AuthorizationRequest,
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>> = emptyMap(),
        parEndpointUri: String? = null,
    ): AuthorizationRequestResult {
        val values = parameters[DPoPConstants.JWK_THUMBPRINT_PARAMETER].orEmpty()
        if (values.size > 1) return invalidDPoPAuthorizationRequest("Multiple values for dpop_jkt are not allowed")

        val thumbprint = values.singleOrNull()?.takeUnless(String::isEmpty)
        if (thumbprint != null && !isSha256JwkThumbprint(thumbprint)) {
            return invalidDPoPAuthorizationRequest("dpop_jkt must be a base64url-encoded SHA-256 JWK thumbprint")
        }

        val proof = verifyOptionalDPoPProof(headers, parEndpointUri).getOrElse {
            return AuthorizationRequestResult.Failure(dpopVerificationError(it, OAuthErrorCodes.INVALID_REQUEST))
        }
        if (proof != null && thumbprint != null && proof.jwkThumbprint != thumbprint) {
            return invalidDPoPAuthorizationRequest("dpop_jkt does not match the DPoP proof key")
        }

        val binding = (proof?.jwkThumbprint ?: thumbprint)?.let { DPoPBinding.Bound(it) } ?: DPoPBinding.Unbound
        val originalRequest = request.originalRequest()
        val boundRequest = originalRequest.withDpopBinding(binding)
        val preservedRequest = boundRequest.takeIf {
            it.dpopBinding == binding && it.originalRequest()::class == originalRequest::class
        } ?: AuthorizationRequestWithBindings(originalRequest, binding)
        return AuthorizationRequestResult.Success(preservedRequest)
    }

    private fun isSha256JwkThumbprint(value: String): Boolean {
        // An unpadded base64url encoding of a 32-byte SHA-256 digest has 43 characters.
        if (value.length != 43) return false
        return try {
            value.decodeFromBase64Url().encodeToBase64Url() == value
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun invalidDPoPAuthorizationRequest(description: String): AuthorizationRequestResult.Failure =
        AuthorizationRequestResult.Failure(OAuthError(OAuthErrorCodes.INVALID_REQUEST, description))

    override suspend fun createPushedAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
    ): PushedAuthorizationResponseResult {
        validatePkce(authorizationRequest)?.let { return PushedAuthorizationResponseResult.Failure(it) }
        if (authorizationRequest.dpopBinding == null) {
            return PushedAuthorizationResponseResult.Failure(
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "PAR requires a validated authorization request"),
            )
        }
        if (config.pushedAuthorizationConfig == null && config.pushedAuthorizationEndpointHandlers.count() == 0) {
            return PushedAuthorizationResponseResult.Failure(
                OAuthError(
                    error = OAuthErrorCodes.SERVER_ERROR,
                    description = "Pushed authorization requests are not configured",
                )
            )
        }

        validateParRedirectUri(authorizationRequest.requestForm)?.let { return PushedAuthorizationResponseResult.Failure(it) }

        val failures = mutableListOf<PushedAuthorizationResponseResult.Failure>()

        for (handler in config.pushedAuthorizationEndpointHandlers) {
            when (val result = handler.handlePushedAuthorizationEndpointRequest(authorizationRequest)) {
                is PushedAuthorizationResponseResult.Success -> return result
                is PushedAuthorizationResponseResult.Failure -> failures += result
            }
        }

        return failures.firstOrNull() ?: PushedAuthorizationResponseResult.Failure(
            OAuthError(
                error = OAuthErrorCodes.SERVER_ERROR,
                description = "No pushed authorization endpoint handler is configured",
            )
        )
    }

    override fun writePushedAuthorizationError(error: OAuthError): PushedAuthorizationResponseHttp =
        PushedAuthorizationResponseHttp(
            status = error.httpStatus ?: oauthJsonErrorStatus(error),
            payload = oauthErrorPayload(error),
            headers = error.responseHeaders + OpenId4VciResponseHeaders.NO_STORE_WITH_PRAGMA,
        )

    override fun writePushedAuthorizationError(
        authorizationRequest: AuthorizationRequest,
        error: OAuthError,
    ): PushedAuthorizationResponseHttp =
        writePushedAuthorizationError(error)

    override fun writePushedAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
        response: PushedAuthorizationResponse,
    ): PushedAuthorizationResponseHttp =
        PushedAuthorizationResponseHttp(
            status = 201,
            payload = buildMap {
                put("request_uri", JsonPrimitive(response.requestUri))
                put("expires_in", JsonPrimitive(response.expiresIn))
            },
        )

    override suspend fun createAccessTokenRequest(
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>>,
        session: Session?,
        tokenEndpointUri: String?,
    ): AccessTokenRequestResult {
        if (config.clientAuthenticationServiceResolver == null &&
            isAnonymousPreAuthorizedCodeTokenRequest(parameters, headers) &&
            !config.preAuthorizedCodeIssuer.anonymousAccessSupported
        ) {
            return AccessTokenRequestResult.Failure(
                OAuthError(OAuthErrorCodes.INVALID_CLIENT, "Anonymous pre-authorized code access is not supported"),
            )
        }

        val authResult =
            if (config.clientAuthenticationServiceResolver == null && canSkipTokenClientAuthentication(
                    parameters,
                    headers
                )
            ) {
                ClientAuthenticationResult.Unauthenticated
            } else {
                authenticateClient(
                    endpoint = ClientAuthenticationEndpoint.TOKEN,
                    parameters = parameters,
                    headers = headers,
                )
            }

        val authenticatedClient = when (authResult) {
            is ClientAuthenticationResult.Authenticated -> authResult.client
            is ClientAuthenticationResult.Failure -> return AccessTokenRequestResult.Failure(authResult.error)
            ClientAuthenticationResult.Unauthenticated -> null
        }

        val validationResult = validateAccessTokenRequest(
            parameters = when (
                val resolution = parameters.withAuthenticatedClientId(authenticatedClient)
            ) {
                is ClientIdParameterResolution.Success -> resolution.parameters
                is ClientIdParameterResolution.Failure -> return AccessTokenRequestResult.Failure(resolution.error)
            },
            session = session,
            authenticatedClient = authenticatedClient,
        )

        return when (validationResult) {
            is AccessTokenRequestResult.Success -> bindTokenRequestToDPoP(
                result = validationResult,
                headers = headers,
                tokenEndpointUri = tokenEndpointUri,
            )

            is AccessTokenRequestResult.Failure -> validationResult
        }
    }

    private suspend fun bindTokenRequestToDPoP(
        result: AccessTokenRequestResult.Success,
        headers: Map<String, List<String>>,
        tokenEndpointUri: String?,
    ): AccessTokenRequestResult {
        val proof = verifyOptionalDPoPProof(headers, tokenEndpointUri).getOrElse {
            return AccessTokenRequestResult.Failure(dpopVerificationError(it, OAuthErrorCodes.INVALID_DPOP_PROOF))
        }
        if (proof != null) {
            return AccessTokenRequestResult.Success(result.request.withDpopJwkThumbprint(proof.jwkThumbprint))
        }
        return if (config.requireDpop()) invalidDPoPTokenRequest("DPoP proof is required") else result
    }

    private fun dpopVerificationError(cause: Throwable, invalidProofCode: String): OAuthError =
        if (cause is DPoPReplayUnavailableException) {
            OAuthError(OAuthErrorCodes.TEMPORARILY_UNAVAILABLE, cause.message, httpStatus = 503)
        } else {
            OAuthError(invalidProofCode, clientErrorDescription(cause, "DPoP proof could not be verified"))
        }

    private suspend fun verifyOptionalDPoPProof(
        headers: Map<String, List<String>>,
        endpointUri: String?,
    ): Result<VerifiedDPoPProof?> {
        val proofHeaders = headers.entries
            .asSequence()
            .filter { (name, _) -> name.equals(DPoPConstants.HEADER_NAME, ignoreCase = true) }
            .flatMap { (_, values) -> values.asSequence() }
            .toList()
        if (proofHeaders.isEmpty()) return Result.success(null)

        return try {
            val proof = proofHeaders.singleOrNull()?.takeIf { it.isNotBlank() }
                ?: throw ClientRequestException("Request must contain exactly one DPoP proof")
            val verifier = requireNotNull(config.dpopProofVerifier) { "DPoP proof verification is not configured" }
            val targetUri = requireNotNull(endpointUri?.takeIf { it.isNotBlank() }) {
                "Endpoint URI is required for DPoP verification"
            }
            Result.success(verifier.verify(DPoPProofVerificationRequest(proof, HTTP_POST, targetUri)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun invalidDPoPTokenRequest(description: String): AccessTokenRequestResult.Failure =
        AccessTokenRequestResult.Failure(
            OAuthError(OAuthErrorCodes.INVALID_DPOP_PROOF, description),
        )

    private fun canSkipTokenClientAuthentication(
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>>,
    ): Boolean =
        config.preAuthorizedCodeIssuer.anonymousAccessSupported &&
                isAnonymousPreAuthorizedCodeTokenRequest(parameters, headers)

    private fun validateAccessTokenRequest(
        parameters: Map<String, List<String>>,
        session: Session?,
        authenticatedClient: AuthenticatedClient?,
    ): AccessTokenRequestResult =
        when (val result = config.accessTokenRequestValidator.validate(
            parameters = parameters,
            session = session ?: DefaultSession()
        )) {
            is AccessTokenRequestResult.Success ->
                AccessTokenRequestResult.Success(result.request.withAuthenticatedClient(authenticatedClient))

            is AccessTokenRequestResult.Failure -> result
        }

    private suspend fun authenticateClient(
        endpoint: ClientAuthenticationEndpoint,
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>>,
    ): ClientAuthenticationResult {
        val resolution = resolveClientAuthentication(endpoint, parameters, headers)

        if (resolution.skipAuthentication) {
            return ClientAuthenticationResult.Unauthenticated
        }

        return ClientAuthenticationService(resolution.serviceConfig).authenticate(
            endpoint = endpoint,
            parameters = parameters,
            headers = headers,
            context = resolution.context,
        )
    }

    private suspend fun resolveClientAuthentication(
        endpoint: ClientAuthenticationEndpoint,
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>>,
    ): ClientAuthenticationServiceResolution =
        config.clientAuthenticationServiceResolver?.resolve(endpoint, parameters, headers)
            ?: ClientAuthenticationServiceResolution(
                serviceConfig = config.clientAuthenticationServiceConfig,
                context = ClientAuthenticationContext(authorizationServerIssuer = config.authorizationServerIssuer),
            )

    private suspend fun requiresClientAttestation(clientId: String?, anonymousPreAuthorizedAccess: Boolean): Boolean {
        if (anonymousPreAuthorizedAccess) return false
        val resolution = resolveClientAuthentication(
            ClientAuthenticationEndpoint.TOKEN,
            clientId?.let { mapOf("client_id" to listOf(it)) }.orEmpty(), emptyMap(),
        )
        return !resolution.skipAuthentication && resolution.serviceConfig.methodsForEndpoint(ClientAuthenticationEndpoint.TOKEN) ==
            setOf(ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH)
    }

    override suspend fun createAccessTokenResponse(
        request: AccessTokenRequest,
        options: TokenResponseOptions,
    ): AccessTokenResponseResult {
        for (handler in config.tokenEndpointHandlers.toList()) {
            if (!handler.canHandleTokenEndpointRequest(request)) {
                continue
            }

            val result = try {
                handler.handleTokenEndpointRequest(request, options)
            } catch (failure: InvalidTokenCredentialAuthorization) {
                return AccessTokenResponseResult.Failure(failure.request, failure.error)
            }
            return when (result) {
                is AccessTokenResponseResult.Success -> result.copy(
                    response = result.credentialAuthorization?.let { authorization ->
                        if (authorization.includeInResponse) result.response.withAuthorizationDetails(authorization.authorizationDetails)
                        else result.response
                    } ?: result.response.withOptions(options, result.request),
                )

                is AccessTokenResponseResult.Failure -> result
            }
        }

        val description = request.grantTypes.joinToString(" ").takeIf { it.isNotBlank() }
        return AccessTokenResponseResult.Failure(
            request = request.withSession(null),
            error = OAuthError(OAuthErrorCodes.UNSUPPORTED_GRANT_TYPE, description),
        )
    }

    override fun writeAccessTokenError(error: OAuthError): AccessTokenResponseHttp =
        AccessTokenResponseHttp(
            status = error.httpStatus ?: if (error.error == OAuthErrorCodes.TEMPORARILY_UNAVAILABLE) 400 else oauthJsonErrorStatus(error),
            headers = error.responseHeaders + OpenId4VciResponseHeaders.NO_STORE_WITH_PRAGMA,
            payload = buildMap {
                put("error", JsonPrimitive(error.error))
                error.description?.let { put("error_description", JsonPrimitive(it)) }
            },
        )

    override fun writeAccessTokenError(request: AccessTokenRequest, error: OAuthError): AccessTokenResponseHttp =
        writeAccessTokenError(error)

    override fun writeAccessTokenResponse(
        request: AccessTokenRequest,
        response: AccessTokenResponse
    ): AccessTokenResponseHttp =
        AccessTokenResponseHttp(
            status = 200,
            payload = buildMap {
                put("token_type", JsonPrimitive(response.tokenType))
                put("access_token", JsonPrimitive(response.accessToken))
                response.expiresIn?.let { put("expires_in", JsonPrimitive(it)) }
                response.refreshToken?.let { put("refresh_token", JsonPrimitive(it)) }
                response.scope?.let { put("scope", JsonPrimitive(it)) }
                response.extra.forEach { (key, value) ->
                    put(key, value.toJsonElement())
                }
            },
        )

    private fun Any?.toJsonElement(): JsonElement = when (this) {
        null -> JsonNull
        is JsonElement -> this
        is String -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is Int -> JsonPrimitive(this)
        is Long -> JsonPrimitive(this)
        is Float -> JsonPrimitive(this)
        is Double -> JsonPrimitive(this)
        is Number -> JsonPrimitive(this.toDouble())
        is Iterable<*> -> buildJsonArray { this@toJsonElement.forEach { add(it.toJsonElement()) } }
        is Array<*> -> buildJsonArray { this@toJsonElement.forEach { add(it.toJsonElement()) } }
        is Map<*, *> -> JsonObject(this.entries.associate { (k, v) -> k.toString() to v.toJsonElement() })
        else -> JsonPrimitive(this.toString())
    }

    private companion object {
        const val HTTP_POST = "POST"
    }

    override suspend fun acceptCredentialRequest(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        credentialIdentifier: String,
        credentialConfigurationId: String,
        proofValidationContext: CredentialProofValidationContext,
    ): AcceptedCredentialRequest {
        request.credentialResponseEncryption?.let { encryption ->
            try {
                config.credentialResponseEncryptor.validate(encryption)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw CredentialProofValidationException(CredentialErrorCodes.INVALID_ENCRYPTION_PARAMETERS, "Invalid response encryption parameters")
            }
        }
        val verification = when (val result = verifyCredentialProofs(
            request, configuration, proofValidationContext, deferKeyAttestationStatusValidation = true,
        )) {
            is CredentialProofVerification.Success -> result
            is CredentialProofVerification.Failure -> throw CredentialProtocolException(result.error)
        }
        val handler = config.credentialEndpointHandlers.get(configuration.format)
            ?: throw CredentialProofValidationException(CredentialErrorCodes.UNKNOWN_CREDENTIAL_CONFIGURATION, "Unsupported credential format")
        val bindings = verification.bindings
        validateCredentialBindings(handler, configuration, bindings)?.let {
            throw CredentialProofValidationException(it.error, it.description.orEmpty())
        }
        val authentication = (request as? AuthenticatedCredentialRequest)?.authentication
        val required = authentication?.clientAttestationRequired == true ||
            requiresClientAttestation(request.accessTokenClientId, request.anonymousPreAuthorizedAccess)
        val accepted = request.accept(
            credentialIdentifier, credentialConfigurationId, configuration, bindings, verification.proofs,
            authentication?.clientAttestation, required,
        )
        if (!deferredAttestationLifetimeValidator.isValid(accepted, Clock.System.now(), required)) {
            throw CredentialProofValidationException(
                CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, "Accepted attestation evidence is no longer valid",
            )
        }
        // Acceptance captures verified proofs, not permission to deliver. Temporary status
        // failures may remain pending; every delivery still checks the original evidence.
        val status = acceptedStatus(accepted)
        if (status.permanentlyDenied) throw CredentialProtocolException(requireNotNull(status.error()))
        if (!deferredAttestationLifetimeValidator.isValid(accepted, Clock.System.now(), required)) {
            throw CredentialProofValidationException(
                CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, "Accepted attestation evidence expired during status resolution",
            )
        }
        return accepted
    }

    override suspend fun createDeferredCredentialRequest(
        parameters: Map<String, List<String>>,
        accessTokenContext: ProtectedResourceAccessTokenContext,
    ): DeferredCredentialRequestResult {
        deferredAuthenticationError(accessTokenContext)?.let { return it }
        return parseDeferredCredentialRequest(parameters, encrypted = false)
    }

    override suspend fun createDeferredCredentialRequest(
        encryptedRequest: String,
        accessTokenContext: ProtectedResourceAccessTokenContext,
    ): DeferredCredentialRequestResult {
        deferredAuthenticationError(accessTokenContext)?.let { return it }
        val decryptor = config.credentialRequestDecryptor ?: return DeferredCredentialRequestResult.Failure(
            CredentialError(CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST, "Credential request encryption is not supported")
        )
        return try {
            parseDeferredCredentialRequest(decryptor.decrypt(encryptedRequest).toParametersMap(), encrypted = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DeferredCredentialRequestResult.Failure(CredentialError(CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST, "Invalid encrypted deferred request"))
        }
    }

    private suspend fun deferredAuthenticationError(context: ProtectedResourceAccessTokenContext): DeferredCredentialRequestResult? =
        when (val result = verifyAccessToken(context)) {
            is AccessTokenVerification.Success -> null
            is AccessTokenVerification.Failure -> DeferredCredentialRequestResult.OAuthFailure(result.error)
        }

    private fun parseDeferredCredentialRequest(parameters: Map<String, List<String>>, encrypted: Boolean): DeferredCredentialRequestResult {
        val transactionId = parameters["transaction_id"]?.singleOrNull()?.takeIf(String::isNotBlank)
            ?: return DeferredCredentialRequestResult.Failure(CredentialError(CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST, "transaction_id is required"))
        val encryptionValues = parameters["credential_response_encryption"]
        val encryption = if (encryptionValues != null) {
            if (!encrypted || encryptionValues.size != 1) return DeferredCredentialRequestResult.Failure(
                CredentialError(CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST, "credential_response_encryption requires an encrypted Deferred Credential Request")
            )
            try {
                Json.decodeFromString<CredentialResponseEncryptionParameters>(encryptionValues.single())
            } catch (e: Exception) {
                return DeferredCredentialRequestResult.Failure(CredentialError(CredentialErrorCodes.INVALID_ENCRYPTION_PARAMETERS, "Invalid response encryption parameters"))
            }
        } else null
        return DeferredCredentialRequestResult.Success(DeferredCredentialRequest(transactionId, encryption))
    }

    override suspend fun createDeferredCredentialResponse(
        request: DeferredCredentialRequest,
        response: CredentialResponse,
        context: DeferredCredentialResponseContext?,
    ): CredentialResponseResult {
        val pending = response.isDeferred
        if (pending && response.transactionId != request.transactionId ||
            context != null && request.transactionId != context.transaction.id || !pending && context == null) {
            return CredentialResponseResult.Failure(
                CredentialError(CredentialErrorCodes.INVALID_TRANSACTION_ID, "Deferred transaction does not match the response context"),
            )
        }
        if (context != null) deferredClaimError(context, checkStatus = !pending)?.let {
            return deferredResponseFailure(it, context, request.credentialResponseEncryption)
        }
        val body = try {
            prepareCredentialResponseBody(response, request.credentialResponseEncryption)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return CredentialResponseResult.Failure(
                CredentialError(
                    CredentialErrorCodes.INVALID_ENCRYPTION_PARAMETERS,
                    clientErrorDescription(e, "Credential response encryption failed"),
                ),
            )
        }
        // Encryption may await a remote key provider; validity is checked before returning success.
        if (context != null) deferredClaimError(context, checkStatus = !pending)?.let {
            return deferredResponseFailure(it, context, request.credentialResponseEncryption)
        }
        return CredentialResponseResult.Success(
            response.copy(preparedBody = body),
            attestationEvidence = context?.takeUnless { pending }?.transaction?.accepted?.attestationEvidence(),
        )
    }

    private suspend fun credentialResponseFailure(request: CredentialRequest, error: CredentialError): CredentialResponseResult =
        deferredResponseFailure(error, (request as? PreparedCredentialRequest)?.deferredContext, request.credentialResponseEncryption)

    private suspend fun deferredResponseFailure(
        error: CredentialError,
        context: DeferredCredentialResponseContext?,
        encryption: CredentialResponseEncryptionParameters?,
    ): CredentialResponseResult {
        if (context == null || error.retryAfterSeconds == null) return CredentialResponseResult.Failure(error)
        // The accepted transaction remains open. Pending responses carry no credentials and
        // check the claim fence/lifetime without repeating an unavailable status lookup.
        return createDeferredCredentialResponse(
            DeferredCredentialRequest(context.transaction.id, encryption),
            context.deferredIssuance.pending(context.transaction.id), context,
        )
    }

    override suspend fun writeDeferredCredentialResponse(request: DeferredCredentialRequest, response: CredentialResponse): CredentialResponseHttp =
        writeCredentialResponse(
            DefaultCredentialRequest(
                client = id.walt.openid4vci.DefaultClient("", emptyList(), emptySet(), emptySet()), credentialIdentifier = null,
                credentialConfigurationId = null, proofs = null,
                credentialResponseEncryption = request.credentialResponseEncryption,
            ), response,
        )

    override suspend fun createCredentialRequest(
        parameters: Map<String, List<String>>,
        session: Session?,
        accessTokenContext: ProtectedResourceAccessTokenContext?
    ): CredentialRequestResult {
        val authentication = when (val tokenResult = verifyAccessToken(accessTokenContext)) {
            is AccessTokenVerification.Success -> tokenResult.authentication
            is AccessTokenVerification.Failure -> return CredentialRequestResult.OAuthFailure(tokenResult.error)
        }
        return when (val result = config.credentialRequestValidator.validate(parameters, session ?: DefaultSession())) {
            is CredentialRequestResult.Success ->
                if (result.request.credentialResponseEncryption != null) {
                    CredentialRequestResult.Failure(
                        CredentialError(
                            CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST,
                            "credential_response_encryption requires an encrypted Credential Request",
                        )
                    )
                } else {
                    CredentialRequestResult.Success(result.request.withAccessTokenAuthentication(authentication))
                }

            is CredentialRequestResult.Failure -> result
            is CredentialRequestResult.OAuthFailure -> result
        }
    }

    override suspend fun createCredentialRequest(
        encryptedCredentialRequest: String,
        session: Session?,
        accessTokenContext: ProtectedResourceAccessTokenContext?
    ): CredentialRequestResult {
        val authentication = when (val tokenResult = verifyAccessToken(accessTokenContext)) {
            is AccessTokenVerification.Success -> tokenResult.authentication
            is AccessTokenVerification.Failure -> return CredentialRequestResult.OAuthFailure(tokenResult.error)
        }
        val decryptor = config.credentialRequestDecryptor
            ?: return CredentialRequestResult.Failure(
                CredentialError(
                    CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST,
                    "credential request encryption is not supported",
                )
            )
        val parameters = try {
            decryptor.decrypt(encryptedCredentialRequest).toParametersMap()
        } catch (e: CancellationException) {
            throw e
        } catch (e: CredentialRequestEncryptionNotSupported) {
            return CredentialRequestResult.Failure(
                CredentialError(CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST, e.message)
            )
        } catch (e: Exception) {
            return CredentialRequestResult.Failure(
                CredentialError(
                    CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST,
                    clientErrorDescription(e, "Credential request could not be decrypted"),
                )
            )
        }
        return when (val result = config.credentialRequestValidator.validate(parameters, session ?: DefaultSession())) {
            is CredentialRequestResult.Success ->
                CredentialRequestResult.Success(result.request.withAccessTokenAuthentication(authentication))

            is CredentialRequestResult.Failure -> result
            is CredentialRequestResult.OAuthFailure -> result
        }
    }

    override suspend fun createCredentialResponse(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        issuerKey: Key,
        issuerId: String,
        issuanceInputData: CredentialIssuanceInputProvider,
        dataMapping: JsonObject?,
        selectiveDisclosure: SDMap?,
        x5Chain: List<X509Certificate>?,
        display: List<CredentialDisplay>?,
        w3cVersion: String?,
        mDocNameSpacesDataMappingConfig: Map<String, LegacyMdocJsonObjectToCborMappingConfig>?,
        authorizedTransactionDataTypes: List<String>?,
        validFrom: Instant?,
        validUntil: Instant?,
        expectedUpdate: Instant?,
        proofValidationContext: CredentialProofValidationContext?,
        notificationId: String?,
    ): CredentialResponseResult {
        val verification =
            when (val verification = verifyCredentialProofs(request, configuration, proofValidationContext)) {
                is CredentialProofVerification.Success -> verification
                is CredentialProofVerification.Failure -> return credentialResponseFailure(request, verification.error)
            }
        val bindings = verification.bindings
        val handler = config.credentialEndpointHandlers.get(configuration.format)
            ?: return missingCredentialHandler(configuration)
        return issueCredentialBatch(request, configuration, handler, verification, issuanceInputData) { issuanceBatch ->
            handler.sign(
                request = request,
                configuration = configuration,
                issuerKey = issuerKey,
                issuerId = issuerId,
                issuanceBatch = issuanceBatch,
                dataMapping = dataMapping,
                selectiveDisclosure = selectiveDisclosure,
                x5Chain = x5Chain,
                display = display,
                w3cVersion = w3cVersion,
                mDocNameSpacesDataMappingConfig = mDocNameSpacesDataMappingConfig,
                authorizedTransactionDataTypes = authorizedTransactionDataTypes,
                validFrom = validFrom,
                validUntil = validUntil,
                expectedUpdate = expectedUpdate,
            ).withNotificationId(notificationId)
        }
    }

    override suspend fun createCredentialResponse(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        issuerKey: Crypto2CredentialSigningKey,
        issuerId: String,
        issuanceInputData: CredentialIssuanceInputProvider,
        dataMapping: JsonObject?,
        selectiveDisclosure: SDMap?,
        x5Chain: List<X509Certificate>?,
        display: List<CredentialDisplay>?,
        w3cVersion: String?,
        mDocNameSpacesDataMappingConfig: Map<String, LegacyMdocJsonObjectToCborMappingConfig>?,
        authorizedTransactionDataTypes: List<String>?,
        validFrom: Instant?,
        validUntil: Instant?,
        expectedUpdate: Instant?,
        proofValidationContext: CredentialProofValidationContext?,
        notificationId: String?,
    ): CredentialResponseResult {
        val verification =
            when (val verification = verifyCredentialProofs(request, configuration, proofValidationContext)) {
                is CredentialProofVerification.Success -> verification
                is CredentialProofVerification.Failure -> return credentialResponseFailure(request, verification.error)
            }
        val bindings = verification.bindings
        val registeredHandler = config.credentialEndpointHandlers.get(configuration.format)
            ?: return missingCredentialHandler(configuration)
        val handler = registeredHandler as? Crypto2CredentialEndpointHandler
            ?: return CredentialResponseResult.Failure(
                CredentialError(
                    error = CredentialErrorCodes.UNKNOWN_CREDENTIAL_CONFIGURATION,
                    description = "Handler for format ${configuration.format.value} does not support crypto2 signing",
                ),
            )
        return issueCredentialBatch(request, configuration, registeredHandler, verification, issuanceInputData) { issuanceBatch ->
            handler.sign(
                request = request,
                configuration = configuration,
                issuerKey = issuerKey,
                issuerId = issuerId,
                issuanceBatch = issuanceBatch,
                dataMapping = dataMapping,
                selectiveDisclosure = selectiveDisclosure,
                x5Chain = x5Chain,
                display = display,
                w3cVersion = w3cVersion,
                mDocNameSpacesDataMappingConfig = mDocNameSpacesDataMappingConfig,
                authorizedTransactionDataTypes = authorizedTransactionDataTypes,
                validFrom = validFrom,
                validUntil = validUntil,
                expectedUpdate = expectedUpdate,
            ).withNotificationId(notificationId)
        }
    }

    override fun writeCredentialError(error: CredentialError): CredentialResponseHttp =
        CredentialResponseHttp(
            status = if (error.error == OAuthErrorCodes.SERVER_ERROR) 500 else 400,
            headers = OpenId4VciResponseHeaders.NO_STORE_WITH_PRAGMA,
            retryable = error.retryAfterSeconds != null,
            payload = buildMap {
                put("error", JsonPrimitive(error.error))
                error.description?.let { put("error_description", JsonPrimitive(it)) }
            },
        )

    override fun writeCredentialError(request: CredentialRequest, error: CredentialError): CredentialResponseHttp =
        writeCredentialError(error)

    override fun writeCredentialError(error: OAuthError): CredentialResponseHttp {
        val oauth = protectedResourceOAuthErrorHttp(error, AccessTokenAuthorizationScheme.DPOP)
        return CredentialResponseHttp(
            status = oauth.status,
            payload = oauth.payload,
            headers = oauth.headers,
        )
    }

    override fun writeCredentialError(request: CredentialRequest, error: OAuthError): CredentialResponseHttp =
        writeCredentialError(error)

    override suspend fun writeCredentialResponse(
        request: CredentialRequest,
        response: CredentialResponse,
    ): CredentialResponseHttp {
        val body = response.preparedBody ?: try {
            prepareCredentialResponseBody(response, request.credentialResponseEncryption)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return writeCredentialError(
                request,
                CredentialError(
                    CredentialErrorCodes.INVALID_ENCRYPTION_PARAMETERS,
                    clientErrorDescription(e, "Credential response encryption failed"),
                ),
            )
        }
        return CredentialResponseHttp(status = if (response.isDeferred) 202 else 200, body = body, retryable = response.isDeferred)
    }

    private suspend fun prepareCredentialResponseBody(
        response: CredentialResponse,
        encryption: CredentialResponseEncryptionParameters?,
    ): CredentialResponseBody {
        val payload = response.toJsonObject()
        return if (encryption == null) CredentialResponseBody.Json(payload)
        else CredentialResponseBody.EncryptedJwt(config.credentialResponseEncryptor.encrypt(payload, encryption))
    }

    override suspend fun createNotificationRequest(
        parameters: Map<String, List<String>>,
        accessTokenContext: ProtectedResourceAccessTokenContext,
    ): NotificationRequestResult {
        val claims = when (val tokenResult = verifyAccessToken(accessTokenContext)) {
            is AccessTokenVerification.Success -> tokenResult.claims
                ?: return NotificationRequestResult.OAuthFailure(
                    OAuthError(OAuthErrorCodes.INVALID_TOKEN, "Access token is missing"),
                )
            is AccessTokenVerification.Failure -> return NotificationRequestResult.OAuthFailure(tokenResult.error)
        }
        return when (val result = config.notificationRequestValidator.validate(parameters)) {
            is NotificationRequestValidationResult.Success ->
                NotificationRequestResult.Success(request = result.request, tokenClaims = claims)
            is NotificationRequestValidationResult.Failure -> NotificationRequestResult.Failure(result.error)
        }
    }

    override fun createNotificationResponse(
        request: NotificationRequest,
        storedNotifications: List<IssuedCredentialNotification>,
        authorizedCredentialIdentifiers: Set<String>,
    ): NotificationResponseResult {
        val match = storedNotifications.firstOrNull { it.notificationId == request.notificationId }
        if (match == null || match.credentialIdentifier !in authorizedCredentialIdentifiers) {
            return NotificationResponseResult.Failure(NotificationError(NotificationErrorCodes.INVALID_NOTIFICATION_ID))
        }
        if (match.event == request.event && match.eventDescription == request.eventDescription) {
            return NotificationResponseResult.Success()
        }
        return NotificationResponseResult.Success(change = IssuedCredentialNotificationChange(
            credentialIdentifier = match.credentialIdentifier,
            event = request.event,
            eventDescription = request.eventDescription,
        ))
    }

    override fun writeNotificationError(error: NotificationError): NotificationResponseHttp = notificationErrorHttp(error)

    override fun writeNotificationError(
        error: OAuthError,
        scheme: AccessTokenAuthorizationScheme,
    ): NotificationResponseHttp = notificationOAuthErrorHttp(error, scheme)

    override fun writeNotificationResponse(result: NotificationResponseResult): NotificationResponseHttp = when (result) {
        is NotificationResponseResult.Success -> notificationSuccessHttp()
        is NotificationResponseResult.Failure -> notificationErrorHttp(result.error)
    }

    private fun CredentialResponseResult.withNotificationId(notificationId: String?): CredentialResponseResult {
        if (notificationId.isNullOrBlank()) return this
        val success = this as? CredentialResponseResult.Success ?: return this
        if (success.response.credentials.isNullOrEmpty()) return this
        return success.copy(response = success.response.copy(notificationId = notificationId))
    }

    private suspend fun verifyAccessToken(
        accessTokenContext: ProtectedResourceAccessTokenContext?,
    ): AccessTokenVerification {
        if (accessTokenContext == null) return AccessTokenVerification.Success(null)
        val verifier = config.accessTokenVerifier
            ?: return AccessTokenVerification.Failure(
                OAuthError(OAuthErrorCodes.SERVER_ERROR, "access token verifier not configured"),
            )
        return try {
            val claims = verifier.verify(
                token = accessTokenContext.authorization.token,
                expectedIssuer = accessTokenContext.expectedIssuer,
                expectedAudience = accessTokenContext.expectedAudience,
            )
            claims[AuthorizationGrant.TOKEN_CLAIM]?.let { claim ->
                val grantId = (claim as? JsonPrimitive)?.takeIf { it.isString }?.content
                val active = try {
                    val grant = grantId?.let { config.authorizationCodeRepository.get(it) }
                    grant?.isActiveAt(config.authorizationCodeConfig.clock.now()) == true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return AccessTokenVerification.Failure(OAuthError(OAuthErrorCodes.SERVER_ERROR, "Authorization grant lookup failed"))
                }
                if (!active) return AccessTokenVerification.Failure(invalidAccessToken("Authorization grant is inactive"))
            }
            verifyAccessTokenBinding(accessTokenContext, claims)
                ?.let { AccessTokenVerification.Failure(it) }
                ?: AccessTokenVerification.Success(claims, verifiedCredentialAuthentication(claims))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AccessTokenVerification.Failure(
                invalidAccessToken(clientErrorDescription(e, "Access token could not be verified")),
            )
        }
    }

    private fun verifiedCredentialAuthentication(claims: JsonObject): CredentialRequestAuthentication {
        val clientId = claims[JwtPayloadClaims.CLIENT_ID]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        val original = claims.verifiedClientAuthentication()
        val attestation = claims.verifiedClientAttestation()
        val anonymous = clientId == null && (original?.anonymousPreAuthorizedAccess == true ||
            claims[JwtPayloadClaims.PRE_AUTHORIZED_CODE]?.jsonPrimitive?.contentOrNull != null)
        return CredentialRequestAuthentication(
            clientId, anonymous, attestation,
            clientAttestationRequired = attestation != null || original?.method == ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH,
        )
    }

    private fun CredentialRequest.withAccessTokenAuthentication(
        authentication: CredentialRequestAuthentication?,
    ): CredentialRequest {
        val verified = authentication ?: return this
        return AuthenticatedCredentialRequest(
            withAccessTokenClient(verified.clientId, verified.anonymousPreAuthorizedAccess), verified,
        )
    }

    private suspend fun deferredCredentialError(request: CredentialRequest): CredentialError? {
        if (request !is PreparedCredentialRequest) return null
        request.deferredContext?.let { return deferredClaimError(it) }
        val required = request.accepted.clientAttestationRequired ?:
            requiresClientAttestation(request.accessTokenClientId, request.anonymousPreAuthorizedAccess)
        if (!deferredAttestationLifetimeValidator.isValid(request.accepted, Clock.System.now(), required)) {
            return CredentialError(CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, "Accepted attestation evidence is no longer valid")
        }
        acceptedStatusError(request.accepted)?.let { return it }
        return if (deferredAttestationLifetimeValidator.isValid(request.accepted, Clock.System.now(), required)) null
        else CredentialError(CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, "Accepted attestation evidence is no longer valid")
    }

    private suspend fun deferredClaimError(context: DeferredCredentialResponseContext, checkStatus: Boolean = true): CredentialError? = try {
        val accepted = context.transaction.accepted
        val required = accepted.clientAttestationRequired ?:
            requiresClientAttestation(accepted.request.accessTokenClientId, accepted.request.anonymousPreAuthorizedAccess)
        context.deferredIssuance.validateClaim(
            context.sessionId, context.transaction, required, attestationStatusValidator.takeIf { checkStatus },
        )
        null
    } catch (e: CredentialProtocolException) {
        e.error
    }

    private suspend fun acceptedStatus(accepted: AcceptedCredentialRequest): AttestationStatusResult =
        attestationStatusValidator.validate(accepted.statusEvidence())

    private suspend fun acceptedStatusError(accepted: AcceptedCredentialRequest): CredentialError? = acceptedStatus(accepted).error()

    private suspend fun verifyCredentialProofs(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        proofValidationContext: CredentialProofValidationContext?,
        deferKeyAttestationStatusValidation: Boolean = false,
    ): CredentialProofVerification {
        if (request is PreparedCredentialRequest) {
            deferredCredentialError(request)?.let { return CredentialProofVerification.Failure(it) }
            if (request.accepted.configuration != configuration) return CredentialProofVerification.Failure(
                CredentialError(CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST, "Accepted credential configuration has changed")
            )
            return CredentialProofVerification.Success(request.bindings)
        }
        return try {
            val collection = validateCredentialProofRequest(request.proofs, configuration, proofValidationContext)
            val shouldVerifyProofs = configuration.proofTypesSupported != null ||
                    (proofValidationContext != null && request.proofs != null)
            if (!shouldVerifyProofs) return CredentialProofVerification.Success(emptyList())

            val context = proofValidationContext
                ?: throw invalidCredentialProof("Credential proof validation context is required")
            val verification = config.credentialProofVerifier.verify(
                credentialRequest = request,
                credentialConfiguration = configuration,
                context = context.copy(deferKeyAttestationStatusValidation = deferKeyAttestationStatusValidation),
            )
            validateCredentialProofResult(collection, verification)
            CredentialProofVerification.Success(verification.bindings, verification.proofs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CredentialProtocolException) {
            CredentialProofVerification.Failure(e.error)
        } catch (e: CredentialProofValidationException) {
            CredentialProofVerification.Failure(CredentialError(e.errorCode, e.message))
        } catch (e: CredentialProofServiceException) {
            throw e
        } catch (e: Exception) {
            throw CredentialProofServiceException("Credential proof verification failed", e)
        }
    }

    private suspend fun validateCredentialBindings(
        handler: CredentialEndpointHandler,
        configuration: CredentialConfiguration,
        bindings: List<VerifiedCredentialBinding>,
    ): CredentialError? = try {
        handler.validateBindings(configuration, bindings)
        if (bindings.size > 1) {
            val thumbprints = mutableSetOf<String>()
            for (binding in bindings) {
                val thumbprint = Jwk.sha256Thumbprint(binding.holderKey.exportPublicJwk())
                if (!thumbprints.add(thumbprint)) {
                    throw invalidCredentialProof("Each credential copy in this batch requires a distinct holder key")
                }
            }
        }
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: CredentialProofValidationException) {
        CredentialError(e.errorCode, e.message)
    } catch (e: CredentialProofServiceException) {
        throw e
    } catch (e: Exception) {
        throw CredentialProofServiceException("Credential handler binding validation failed", e)
    }

    private suspend fun issueCredentialBatch(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        handler: CredentialEndpointHandler,
        verification: CredentialProofVerification.Success,
        inputs: CredentialIssuanceInputProvider,
        sign: suspend (CredentialIssuanceBatch) -> CredentialResponseResult,
    ): CredentialResponseResult {
        val bindings = verification.bindings
        validateCredentialBindings(handler, configuration, bindings)?.let {
            return CredentialResponseResult.Failure(it)
        }
        val count = bindings.size.coerceAtLeast(1)
        val prepared = inputs.prepare(bindings)
        if (prepared is CredentialResponseResult.Success) {
            check(prepared.response.transactionId == null && prepared.response.credentials?.size == count) {
                "Saved credential response must contain $count issued credentials"
            }
        }
        val result = prepared ?: run {
            val values = inputs.provide(count)
            check(values.size == count) { "Credential issuance input data returned ${values.size} inputs; expected $count" }
            deferredCredentialError(request)?.let { return credentialResponseFailure(request, it) }
            sign(CredentialIssuanceBatch(values, bindings))
        }
        deferredCredentialError(request)?.let { return credentialResponseFailure(request, it) }
        val success = result as? CredentialResponseResult.Success ?: return result
        return success.copy(attestationEvidence = acceptedAttestationEvidence(request, verification.proofs))
    }

    /** A deferred delivery reports the evidence its transaction was accepted with, as validated above. */
    private suspend fun acceptedAttestationEvidence(
        request: CredentialRequest,
        proofs: List<VerifiedCredentialProof>,
    ): CredentialAttestationEvidence? =
        if (request is PreparedCredentialRequest) request.accepted.attestationEvidence()
        else attestationEvidence((request as? AuthenticatedCredentialRequest)?.authentication?.clientAttestation, proofs)

    private fun missingCredentialHandler(configuration: CredentialConfiguration) =
        CredentialResponseResult.Failure(
            CredentialError(
                error = CredentialErrorCodes.UNKNOWN_CREDENTIAL_CONFIGURATION,
                description = "No handler for format ${configuration.format.value}",
            )
        )

    private suspend fun verifyAccessTokenBinding(
        context: ProtectedResourceAccessTokenContext,
        claims: JsonObject,
    ): OAuthError? {
        val boundJwkThumbprint = claims.dpopJwkThumbprint()
            ?: return if (context.authorization.scheme == AccessTokenAuthorizationScheme.BEARER) {
                null
            } else {
                invalidAccessToken("Access token is not DPoP-bound")
            }

        if (context.authorization.scheme != AccessTokenAuthorizationScheme.DPOP) {
            return invalidAccessToken("DPoP-bound access token must use the DPoP authorization scheme")
        }
        if (context.dpopProofHeaderValues.size != 1 || context.dpopProofHeaderValues.single().isBlank()) {
            return invalidDPoPProof("Request must contain exactly one DPoP proof")
        }

        val dpopVerifier = config.dpopProofVerifier
            ?: return invalidDPoPProof("DPoP proof verification is not configured")
        val targetUri = context.targetUri?.takeIf { it.isNotBlank() }
            ?: return invalidDPoPProof("Protected resource URI is required for DPoP verification")
        val verified = try {
            dpopVerifier.verify(
                DPoPProofVerificationRequest(
                    proofJwt = context.dpopProofHeaderValues.single(),
                    method = HTTP_POST,
                    targetUri = targetUri,
                    accessToken = context.authorization.token,
                    expectedJwkThumbprint = boundJwkThumbprint,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: DPoPKeyBindingException) {
            return OAuthError(OAuthErrorCodes.INVALID_TOKEN, e.message)
        } catch (e: Exception) {
            return dpopVerificationError(e, OAuthErrorCodes.INVALID_DPOP_PROOF)
        }

        return if (verified.jwkThumbprint == boundJwkThumbprint) {
            null
        } else {
            invalidAccessToken("Invalid DPoP key binding")
        }
    }

    private fun invalidAccessToken(description: String): OAuthError =
        OAuthError(OAuthErrorCodes.INVALID_TOKEN, description)

    private fun invalidDPoPProof(description: String): OAuthError =
        OAuthError(OAuthErrorCodes.INVALID_DPOP_PROOF, description)

    private sealed class AccessTokenVerification {
        data class Success(
            val claims: JsonObject?,
            val authentication: CredentialRequestAuthentication? = null,
        ) : AccessTokenVerification()
        data class Failure(val error: OAuthError) : AccessTokenVerification()
    }

    private sealed class CredentialProofVerification {
        data class Success(val bindings: List<VerifiedCredentialBinding>, val proofs: List<VerifiedCredentialProof> = emptyList()) : CredentialProofVerification()
        data class Failure(val error: CredentialError) : CredentialProofVerification()
    }

    private fun JsonObject.toParametersMap(): Map<String, List<String>> =
        entries.associate { (key, value) ->
            val encoded = if (value is JsonPrimitive && value.isString) {
                value.content
            } else {
                value.toString()
            }
            key to listOf(encoded)
        }

    private fun appendParams(base: String, parameters: Map<String, String>): String {
        if (parameters.isEmpty()) return base
        val separator = if (base.contains("?")) "&" else "?"
        val query = parameters.entries.joinToString("&") { (key, value) ->
            "${urlEncode(key)}=${urlEncode(value)}"
        }
        return base + separator + query
    }

    private fun appendFragment(base: String, parameters: Map<String, String>): String {
        if (parameters.isEmpty()) return base
        val fragment = parameters.entries.joinToString("&") { (key, value) ->
            "${urlEncode(key)}=${urlEncode(value)}"
        }
        val hashIndex = base.indexOf("#")
        val baseWithoutFragment = if (hashIndex >= 0) base.substring(0, hashIndex) else base
        return "$baseWithoutFragment#$fragment"
    }

    private suspend fun resolveAuthorizationParameters(
        parameters: Map<String, List<String>>,
    ): AuthorizationParameterResolution {
        val requestUriValues = parameters["request_uri"].orEmpty()
        if (requestUriValues.size > 1) {
            return AuthorizationParameterResolution.Failure(
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Multiple values for request_uri not allowed")
            )
        }

        val requestUri = requestUriValues.firstOrNull()?.takeIf { it.isNotBlank() }
        val pushedAuthorizationConfig = config.pushedAuthorizationConfig
        val required = pushedAuthorizationConfig?.enforcePushedAuthorizationRequests?.invoke() == true
        if (requestUri == null) {
            return if (required) {
                AuthorizationParameterResolution.Failure(
                    OAuthError(
                        error = OAuthErrorCodes.INVALID_REQUEST,
                        description = "Pushed authorization requests are required",
                    )
                )
            } else {
                AuthorizationParameterResolution.Direct(parameters)
            }
        }

        if (pushedAuthorizationConfig == null) {
            return AuthorizationParameterResolution.Failure(
                OAuthError(
                    error = OAuthErrorCodes.INVALID_REQUEST_URI,
                    description = "request_uri is not supported",
                )
            )
        }

        val clientIdValues = parameters["client_id"].orEmpty()
        val clientId = when (clientIdValues.size) {
            0 -> return AuthorizationParameterResolution.Failure(
                OAuthError(
                    error = OAuthErrorCodes.INVALID_REQUEST,
                    description = "client_id is required when using request_uri",
                )
            )

            1 -> clientIdValues.first()
            else -> return AuthorizationParameterResolution.Failure(
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Multiple values for client_id not allowed")
            )
        }

        val requestId = PushedAuthorizationResponse.extractRequestId(
            requestUri = requestUri,
            requestUriPrefix = pushedAuthorizationConfig.requestUriPrefix,
        ) ?: return AuthorizationParameterResolution.Failure(
            OAuthError(
                error = if (required && !requestUri.startsWith(pushedAuthorizationConfig.requestUriPrefix)) {
                    OAuthErrorCodes.INVALID_REQUEST
                } else {
                    OAuthErrorCodes.INVALID_REQUEST_URI
                },
                description = "request_uri is invalid",
            )
        )

        val entry = pushedAuthorizationConfig.repository.get(requestId, Clock.System.now())
            ?: return AuthorizationParameterResolution.Failure(
                OAuthError(
                    error = OAuthErrorCodes.INVALID_REQUEST_URI,
                    description = "request_uri is invalid, expired, or already consumed",
                )
            )

        if (entry.clientId != clientId) {
            return AuthorizationParameterResolution.Failure(
                OAuthError(
                    error = OAuthErrorCodes.INVALID_REQUEST,
                    description = "client_id mismatch between pushed and authorization requests",
                )
            )
        }

        if (entry.authorizationRequest.dpopBinding == null) {
            return AuthorizationParameterResolution.Failure(
                OAuthError(OAuthErrorCodes.INVALID_REQUEST_URI, "Push a new authorization request"),
            )
        }

        return AuthorizationParameterResolution.Pushed(requestId, entry.authorizationRequest)
    }

    private fun oauthErrorPayload(error: OAuthError): Map<String, JsonElement> =
        buildMap {
            put("error", JsonPrimitive(error.error))
            error.description?.let { put("error_description", JsonPrimitive(it)) }
        }

    private fun oauthJsonErrorStatus(error: OAuthError): Int =
        when (error.error) {
            OAuthErrorCodes.INVALID_CLIENT,
            OAuthErrorCodes.INVALID_TOKEN -> 401

            OAuthErrorCodes.INSUFFICIENT_SCOPE -> 403
            OAuthErrorCodes.SERVER_ERROR,
            OAuthErrorCodes.TEMPORARILY_UNAVAILABLE -> 500

            else -> 400
        }

    private fun Map<String, List<String>>.withAuthenticatedClientId(
        authenticatedClient: AuthenticatedClient?,
    ): ClientIdParameterResolution {
        if (authenticatedClient == null) {
            return ClientIdParameterResolution.Success(this)
        }

        val clientIdValues = this["client_id"].orEmpty().filter { it.isNotBlank() }
        if (clientIdValues.size > 1) {
            return ClientIdParameterResolution.Failure(
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Multiple values for client_id not allowed"),
            )
        }

        val providedClientId = clientIdValues.firstOrNull()
        if (providedClientId != null && providedClientId != authenticatedClient.id) {
            return ClientIdParameterResolution.Failure(
                OAuthError(
                    error = OAuthErrorCodes.INVALID_CLIENT,
                    description = "client_id does not match authenticated client",
                ),
            )
        }

        return if (providedClientId == null) {
            ClientIdParameterResolution.Success(this + ("client_id" to listOf(authenticatedClient.id)))
        } else {
            ClientIdParameterResolution.Success(this)
        }
    }

    private sealed class AuthorizationParameterResolution {
        data class Direct(val parameters: Map<String, List<String>>) : AuthorizationParameterResolution()
        data class Pushed(val requestId: String, val request: AuthorizationRequest) : AuthorizationParameterResolution()
        data class Failure(val error: OAuthError) : AuthorizationParameterResolution()
    }

    private sealed class ClientIdParameterResolution {
        data class Success(val parameters: Map<String, List<String>>) : ClientIdParameterResolution()
        data class Failure(val error: OAuthError) : ClientIdParameterResolution()
    }
}
