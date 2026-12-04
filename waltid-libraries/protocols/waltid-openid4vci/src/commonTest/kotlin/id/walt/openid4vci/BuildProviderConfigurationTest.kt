package id.walt.openid4vci

import id.walt.openid4vci.clientauth.AuthenticatedClient
import id.walt.openid4vci.clientauth.ClientAuthenticationContext
import id.walt.openid4vci.clientauth.ClientAuthenticationEndpoint
import id.walt.openid4vci.clientauth.ClientAuthenticationMethods
import id.walt.openid4vci.clientauth.ClientAuthenticationResult
import id.walt.openid4vci.clientauth.ClientAuthenticationServiceConfig
import id.walt.openid4vci.clientauth.ClientAuthenticationServiceResolution
import id.walt.openid4vci.clientauth.ClientAuthenticationMethod
import id.walt.openid4vci.clientauth.attestation.ClientAttestationConfig
import id.walt.openid4vci.clientauth.attestation.InMemoryClientAttestationProofReplayStore
import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerificationResult
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerifier
import id.walt.openid4vci.core.DefaultOAuth2Provider
import id.walt.openid4vci.core.buildOAuth2Provider
import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.core.OAuth2ProviderConfig
import id.walt.openid4vci.core.PushedAuthorizationConfig
import id.walt.openid4vci.preauthorized.DefaultPreAuthorizedCodeIssuer
import id.walt.openid4vci.repository.authorization.InMemoryAuthorizationCodeRepository
import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.repository.preauthorized.InMemoryPreAuthorizedCodeRepository
import id.walt.openid4vci.requests.authorization.AuthorizationRequest
import id.walt.openid4vci.repository.refresh.InMemoryRefreshTokenRepository
import id.walt.openid4vci.requests.token.AccessTokenRequest
import id.walt.openid4vci.handlers.endpoints.authorization.AuthorizationEndpointHandlers
import id.walt.openid4vci.handlers.endpoints.credential.CredentialEndpointHandlers
import id.walt.openid4vci.handlers.endpoints.par.PushedAuthorizationEndpointHandler
import id.walt.openid4vci.handlers.endpoints.token.TokenEndpointHandlers
import id.walt.openid4vci.validation.AccessTokenRequestValidator
import id.walt.openid4vci.validation.AuthorizationRequestValidator
import id.walt.openid4vci.validation.DefaultAccessTokenRequestValidator
import id.walt.openid4vci.validation.DefaultAuthorizationRequestValidator
import id.walt.openid4vci.validation.DefaultCredentialRequestValidator
import id.walt.openid4vci.handlers.endpoints.token.TokenEndpointHandler
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.token.AccessTokenRequestResult
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult
import id.walt.openid4vci.requests.token.DefaultAccessTokenRequest
import id.walt.openid4vci.responses.token.TokenResponseOptions
import id.walt.openid4vci.responses.token.TokenCredentialAuthorization
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.responses.token.AccessTokenResponse
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BuildProviderConfigurationTest {

    @Test
    fun `buildProvider registers default handlers`() {
        val config = createTestConfig(
            authorizationRequestValidator = stubAuthorizeValidator(),
            accessRequestValidator = stubAccessValidator(),
        )

        val provider = buildOAuth2Provider(config)
        assertIs<OAuth2Provider>(provider)
        assertEquals(1, config.authorizationEndpointHandlers.count())
        assertEquals(3, config.tokenEndpointHandlers.count())
    }

    @Test
    fun `buildProvider registers default PAR handler when PAR is configured`() {
        val config = createTestConfig(
            authorizationRequestValidator = stubAuthorizeValidator(),
            accessRequestValidator = stubAccessValidator(),
        ).copy(
            pushedAuthorizationConfig = PushedAuthorizationConfig(
                repository = InMemoryPARRepository(),
            )
        )

        val provider = buildOAuth2Provider(config)
        assertIs<OAuth2Provider>(provider)
        assertEquals(1, config.pushedAuthorizationEndpointHandlers.count())
    }

    @Test
    fun `buildProvider rejects PAR handlers without PAR configuration`() {
        val config = createTestConfig().apply {
            pushedAuthorizationEndpointHandlers.append(NoopPushedAuthorizationHandler)
        }

        val failure = assertFailsWith<IllegalStateException> {
            buildOAuth2Provider(config)
        }

        assertEquals("PAR endpoint handlers require pushedAuthorizationConfig", failure.message)
    }

    @Test
    fun `buildProvider rejects PAR configuration without handlers`() {
        val config = createTestConfig().copy(
            pushedAuthorizationConfig = PushedAuthorizationConfig(
                repository = InMemoryPARRepository(),
            )
        )

        val failure = assertFailsWith<IllegalStateException> {
            buildOAuth2Provider(
                config = config,
                includePushedAuthorizationDefaultHandlers = false,
            )
        }

        assertEquals("PAR is configured but no pushed authorization endpoint handler is registered", failure.message)
    }

    @Test
    fun `buildProvider allows custom PAR handler with PAR configuration`() {
        val config = createTestConfig().copy(
            pushedAuthorizationConfig = PushedAuthorizationConfig(
                repository = InMemoryPARRepository(),
            )
        ).apply {
            pushedAuthorizationEndpointHandlers.append(NoopPushedAuthorizationHandler)
        }

        val provider = buildOAuth2Provider(
            config = config,
            includePushedAuthorizationDefaultHandlers = false,
        )

        assertIs<OAuth2Provider>(provider)
        assertEquals(1, config.pushedAuthorizationEndpointHandlers.count())
    }

    @Test
    fun `buildProvider surfaces validator failures`() = runTest {
        val failingValidator = AuthorizationRequestValidator {
            AuthorizationRequestResult.Failure(OAuthError("invalid_client"))
        }
        val config = createTestConfig(
            authorizationRequestValidator = failingValidator,
            accessRequestValidator = stubAccessValidator(),
        )

        val provider = buildOAuth2Provider(config)
        val result = provider.createAuthorizationRequest(emptyMap())
        assertTrue(result is AuthorizationRequestResult.Failure)
        assertEquals("invalid_client", result.error.error)
    }

    @Test
    fun `buildProvider uses configured client authentication methods`() = runTest {
        val clientAuthenticationMethod = RecordingClientAuthenticationMethod(
            name = ClientAuthenticationMethods.CLIENT_SECRET_POST,
        )
        val config = createTestConfig(
            accessRequestValidator = stubAccessValidator(),
        ).copy(
            clientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(
                methods = listOf(clientAuthenticationMethod),
                methodsByEndpoint = mapOf(
                    ClientAuthenticationEndpoint.TOKEN to setOf(ClientAuthenticationMethods.CLIENT_SECRET_POST),
                ),
            ),
        )

        val provider = buildOAuth2Provider(config)
        val result = provider.createAccessTokenRequest(
            mapOf(
                "grant_type" to listOf(GrantType.AuthorizationCode.value),
                "client_id" to listOf("client-id"),
                "client_secret" to listOf("secret"),
            ),
        )

        assertIs<AccessTokenRequestResult.Failure>(result)
        assertEquals(1, clientAuthenticationMethod.calls)
        assertEquals(ClientAuthenticationEndpoint.TOKEN, clientAuthenticationMethod.lastEndpoint)
    }

    @Test
    fun `client authentication resolver result takes precedence over configured methods`() = runTest {
        val configuredMethod = RecordingClientAuthenticationMethod(
            name = ClientAuthenticationMethods.CLIENT_SECRET_POST,
        )
        val resolvedMethod = RecordingClientAuthenticationMethod(
            name = ClientAuthenticationMethods.PRIVATE_KEY_JWT,
        )
        val provider = buildOAuth2Provider(
            createTestConfig(
                accessRequestValidator = stubAccessValidator(),
            ).copy(
                clientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(
                    methods = listOf(configuredMethod),
                    methodsByEndpoint = mapOf(
                        ClientAuthenticationEndpoint.TOKEN to setOf(ClientAuthenticationMethods.CLIENT_SECRET_POST),
                    ),
                ),
                clientAuthenticationServiceResolver = { endpoint, _, _ ->
                    ClientAuthenticationServiceResolution(
                        serviceConfig = ClientAuthenticationServiceConfig(
                            methods = listOf(resolvedMethod),
                            methodsByEndpoint = mapOf(
                                endpoint to setOf(ClientAuthenticationMethods.PRIVATE_KEY_JWT),
                            ),
                        ),
                    )
                },
            ),
        )

        val result = provider.createAccessTokenRequest(
            mapOf(
                "grant_type" to listOf(GrantType.AuthorizationCode.value),
                "client_id" to listOf("client-id"),
                "client_assertion_type" to listOf("urn:ietf:params:oauth:client-assertion-type:jwt-bearer"),
                "client_assertion" to listOf("assertion"),
            ),
        )

        assertIs<AccessTokenRequestResult.Failure>(result)
        assertEquals(0, configuredMethod.calls)
        assertEquals(1, resolvedMethod.calls)
        assertEquals(ClientAuthenticationEndpoint.TOKEN, resolvedMethod.lastEndpoint)
    }

    @Test
    fun `client authentication resolver can allow unauthenticated endpoint requests`() = runTest {
        val configuredMethod = RecordingClientAuthenticationMethod(
            name = ClientAuthenticationMethods.CLIENT_SECRET_POST,
        )
        val provider = buildOAuth2Provider(
            createTestConfig(
                accessRequestValidator = stubAccessValidator(),
            ).copy(
                clientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(
                    methods = listOf(configuredMethod),
                    methodsByEndpoint = mapOf(
                        ClientAuthenticationEndpoint.TOKEN to setOf(ClientAuthenticationMethods.CLIENT_SECRET_POST),
                    ),
                ),
                clientAuthenticationServiceResolver = { _, _, _ ->
                    ClientAuthenticationServiceResolution(ClientAuthenticationServiceConfig())
                },
            ),
        )

        val result = provider.createAccessTokenRequest(
            mapOf(
                "grant_type" to listOf(GrantType.AuthorizationCode.value),
                "client_id" to listOf("client-id"),
                "client_secret" to listOf("secret"),
            ),
        )

        assertIs<AccessTokenRequestResult.Failure>(result)
        assertEquals(0, configuredMethod.calls)
    }

    @Test
    fun `buildProvider registers default client attestation method when configured`() = runTest {
        val provider = assertIs<DefaultOAuth2Provider>(
            buildOAuth2Provider(
                createTestConfig().copy(
                    authorizationServerIssuer = "https://issuer.example/openid4vci",
                    pushedAuthorizationConfig = PushedAuthorizationConfig(
                        repository = InMemoryPARRepository(),
                    ),
                    clientAttestationConfig = ClientAttestationConfig(
                        NoopClientAttestationVerifier,
                        InMemoryClientAttestationProofReplayStore(),
                    ),
                ),
            )
        )

        assertEquals(
            setOf(ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH),
            provider.config.clientAuthenticationServiceConfig
                .methodsByEndpoint[ClientAuthenticationEndpoint.PUSHED_AUTHORIZATION],
        )
        assertEquals(
            setOf(ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH),
            provider.config.clientAuthenticationServiceConfig
                .methodsByEndpoint[ClientAuthenticationEndpoint.TOKEN],
        )

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createPushedAuthorizationRequest(
                mapOf(
                    "response_type" to listOf(ResponseType.CODE.value),
                    "client_id" to listOf("demo-client"),
                    "redirect_uri" to listOf("https://openid4vci.walt.id/callback"),
                ),
                mapOf(
                    ClientAttestationHeaders.CLIENT_ATTESTATION to listOf("jwt"),
                ),
            )
        )

        assertEquals("invalid_client", result.error.error)
        assertEquals("Exactly one OAuth-Client-Attestation-PoP header is required", result.error.description)
    }

    @Test
    fun `buildProvider requires default client attestation when configured`() = runTest {
        val provider = buildOAuth2Provider(
            createTestConfig().copy(
                pushedAuthorizationConfig = PushedAuthorizationConfig(
                    repository = InMemoryPARRepository(),
                ),
                clientAttestationConfig = ClientAttestationConfig(
                    NoopClientAttestationVerifier,
                    InMemoryClientAttestationProofReplayStore(),
                ),
            ),
        )

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createPushedAuthorizationRequest(
                mapOf(
                    "response_type" to listOf(ResponseType.CODE.value),
                    "client_id" to listOf("demo-client"),
                    "redirect_uri" to listOf("https://openid4vci.walt.id/callback"),
                ),
            )
        )

        assertEquals("invalid_client", result.error.error)
        assertEquals("Client authentication is required for this endpoint", result.error.description)
    }

    @Test
    fun `buildProvider does not register default client attestation when resolver is configured`() {
        val provider = assertIs<DefaultOAuth2Provider>(
            buildOAuth2Provider(
                createTestConfig().copy(
                    clientAuthenticationServiceResolver = { _, _, _ ->
                        ClientAuthenticationServiceResolution(ClientAuthenticationServiceConfig())
                    },
                    clientAttestationConfig = ClientAttestationConfig(
                        NoopClientAttestationVerifier,
                        InMemoryClientAttestationProofReplayStore(),
                    ),
                ),
            )
        )

        assertTrue(provider.config.clientAuthenticationServiceConfig.methods.isEmpty())
        assertTrue(provider.config.clientAuthenticationServiceConfig.methodsByEndpoint.isEmpty())
    }

    @Test
    fun `buildProvider respects configured client authentication endpoint methods`() {
        val configuredMethods = mapOf(
            ClientAuthenticationEndpoint.TOKEN to setOf(ClientAuthenticationMethods.PRIVATE_KEY_JWT),
        )
        val provider = assertIs<DefaultOAuth2Provider>(
            buildOAuth2Provider(
                createTestConfig().copy(
                    clientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(
                        methodsByEndpoint = configuredMethods,
                    ),
                    clientAttestationConfig = ClientAttestationConfig(
                        NoopClientAttestationVerifier,
                        InMemoryClientAttestationProofReplayStore(),
                    ),
                ),
            )
        )

        assertEquals(
            configuredMethods,
            provider.config.clientAuthenticationServiceConfig.methodsByEndpoint,
        )
    }

    @Test
    fun `writeAuthorizationError without request returns bad request`() {
        val provider = buildOAuth2Provider(createTestConfig())

        val response = provider.writeAuthorizationError(OAuthError("invalid_request", "Missing response_type"))

        assertEquals(400, response.status)
        assertEquals(null, response.redirectUri)
        val payload = Json.parseToJsonElement(requireNotNull(response.body)).jsonObject
        assertEquals("invalid_request", payload["error"]?.jsonPrimitive?.content)
        assertEquals("Missing response_type", payload["error_description"]?.jsonPrimitive?.content)
        assertEquals("application/json", response.headers["Content-Type"])
        assertEquals("no-store", response.headers["Cache-Control"])
    }

    @Test
    fun `OAuth errors serialize descriptions using the protocol field name`() {
        val error = Json.encodeToJsonElement(
            OAuthError("invalid_request", "Missing response_type"),
        ).jsonObject

        assertEquals("invalid_request", error["error"]?.jsonPrimitive?.content)
        assertEquals("Missing response_type", error["error_description"]?.jsonPrimitive?.content)
        assertTrue("description" !in error)
    }

    @Test
    fun `writeAccessTokenResponse includes no-store headers`() {
        val provider = buildOAuth2Provider(createTestConfig())
        val request = DefaultAccessTokenRequest(
            client = DefaultClient(
                id = "client-123",
                redirectUris = emptyList(),
                grantTypes = setOf(GrantType.RefreshToken.value),
                responseTypes = emptySet(),
            ),
            grantTypes = setOf(GrantType.RefreshToken.value),
        )

        val response = provider.writeAccessTokenResponse(
            request = request,
            response = AccessTokenResponse(
                accessToken = "access-token",
                refreshToken = "refresh-token",
                scope = "openid email",
            ),
        )

        assertEquals("no-store", response.headers["Cache-Control"])
        assertEquals("no-cache", response.headers["Pragma"])
        assertEquals("refresh-token", response.payload["refresh_token"]?.jsonPrimitive?.content)
        assertEquals("openid email", response.payload["scope"]?.jsonPrimitive?.content)
    }

    @Test
    fun `writeAccessTokenError includes no-store headers`() {
        val provider = buildOAuth2Provider(createTestConfig())

        val response = provider.writeAccessTokenError(OAuthError("invalid_request"))

        assertEquals("no-store", response.headers["Cache-Control"])
        assertEquals("no-cache", response.headers["Pragma"])
    }

    @Test
    fun `buildProvider rejects duplicate grant handlers should fail`() {
        val authorizationCodeRepository = InMemoryAuthorizationCodeRepository()
        val preAuthorizedCodeRepository = InMemoryPreAuthorizedCodeRepository()

        assertFailsWith<IllegalStateException> {
            val duplicateGrantHandlerA = DuplicateGrantHandler()
            val duplicateGrantHandlerB = DuplicateGrantHandler()

            val config = OAuth2ProviderConfig(
                authorizationRequestValidator = DefaultAuthorizationRequestValidator(),
                accessTokenRequestValidator = DefaultAccessTokenRequestValidator(),
                authorizationEndpointHandlers = AuthorizationEndpointHandlers(),
                tokenEndpointHandlers = TokenEndpointHandlers().apply {
                    appendForGrant(GrantType.fromValue("custom_grant"), duplicateGrantHandlerA)
                    appendForGrant(GrantType.fromValue("custom_grant"), duplicateGrantHandlerB)
                },
                authorizationCodeRepository = authorizationCodeRepository,
                preAuthorizedCodeRepository = preAuthorizedCodeRepository,
                preAuthorizedCodeIssuer = DefaultPreAuthorizedCodeIssuer(preAuthorizedCodeRepository),
                accessTokenIssuer = StubTokenIssuer(),
                refreshTokenIssuer = TestRefreshTokenIssuer(),
                refreshTokenVerifier = TestRefreshTokenIssuer(),
                refreshTokenRepository = InMemoryRefreshTokenRepository(),
                credentialRequestValidator = DefaultCredentialRequestValidator(),
                credentialEndpointHandlers = CredentialEndpointHandlers()
            )

            buildOAuth2Provider(
                config = config,
                includeAuthorizationCodeDefaultHandlers = false,
                includePreAuthorizedCodeDefaultHandlers = false,
            )
        }
    }

    @Test
    fun `buildProvider allows custom grant handlers`() {
        val authorizationCodeRepository = InMemoryAuthorizationCodeRepository()
        val preAuthorizedCodeRepository = InMemoryPreAuthorizedCodeRepository()

        val config = OAuth2ProviderConfig(
            authorizationRequestValidator = DefaultAuthorizationRequestValidator(),
            accessTokenRequestValidator = DefaultAccessTokenRequestValidator(),
            authorizationEndpointHandlers = AuthorizationEndpointHandlers(),
            tokenEndpointHandlers = TokenEndpointHandlers().apply {
                appendForGrant(GrantType.Custom("custom_grant"), CustomGrantHandler())
            },
            authorizationCodeRepository = authorizationCodeRepository,
            preAuthorizedCodeRepository = preAuthorizedCodeRepository,
            preAuthorizedCodeIssuer = DefaultPreAuthorizedCodeIssuer(preAuthorizedCodeRepository),
            accessTokenIssuer = StubTokenIssuer(),
            refreshTokenIssuer = TestRefreshTokenIssuer(),
            refreshTokenVerifier = TestRefreshTokenIssuer(),
            refreshTokenRepository = InMemoryRefreshTokenRepository(),
            credentialRequestValidator = DefaultCredentialRequestValidator(),
            credentialEndpointHandlers = CredentialEndpointHandlers()
        )

        assertIs<OAuth2Provider>(
            buildOAuth2Provider(
                config = config,
                includeAuthorizationCodeDefaultHandlers = false,
                includePreAuthorizedCodeDefaultHandlers = false,
            )
        )
    }

    private class DuplicateGrantHandler : TokenEndpointHandler {
        override fun canHandleTokenEndpointRequest(request: AccessTokenRequest): Boolean = true
        override suspend fun handleTokenEndpointRequest(request: AccessTokenRequest, options: TokenResponseOptions): AccessTokenResponseResult =
            AccessTokenResponseResult.Failure(request, OAuthError("unsupported_grant_type"))
    }

    private class CustomGrantHandler : TokenEndpointHandler {
        override fun canHandleTokenEndpointRequest(request: AccessTokenRequest): Boolean =
            request.grantTypes.contains("custom_grant")

        override suspend fun handleTokenEndpointRequest(request: AccessTokenRequest, options: TokenResponseOptions): AccessTokenResponseResult =
            AccessTokenResponseResult.Success(request, AccessTokenResponse(accessToken = "custom"))
    }

    private class RecordingClientAuthenticationMethod(
        override val name: String,
    ) : ClientAuthenticationMethod {
        var calls: Int = 0
            private set
        var lastEndpoint: ClientAuthenticationEndpoint? = null
            private set

        override suspend fun authenticate(
            endpoint: ClientAuthenticationEndpoint,
            parameters: Map<String, List<String>>,
            headers: Map<String, List<String>>,
            context: ClientAuthenticationContext,
        ): ClientAuthenticationResult {
            calls += 1
            lastEndpoint = endpoint
            return ClientAuthenticationResult.Authenticated(
                AuthenticatedClient(
                    id = parameters["client_id"]?.singleOrNull().orEmpty(),
                    authenticationMethod = name,
                ),
            )
        }
    }

    private object NoopPushedAuthorizationHandler : PushedAuthorizationEndpointHandler {
        override suspend fun handlePushedAuthorizationEndpointRequest(
            authorizationRequest: AuthorizationRequest,
            clientAuthentication: Map<String, String>,
        ): PushedAuthorizationResponseResult =
            PushedAuthorizationResponseResult.Failure(OAuthError("server_error"))
    }

    private object NoopClientAttestationVerifier : ClientAttestationVerifier {
        override suspend fun verifyAttestationJwt(
            jwt: String,
            header: JsonObject,
            payload: JsonObject,
        ): ClientAttestationVerificationResult =
            ClientAttestationVerificationResult.Rejected("not used")
    }

    private fun stubAuthorizeValidator(): AuthorizationRequestValidator = AuthorizationRequestValidator {
        AuthorizationRequestResult.Failure(OAuthError("unsupported_response_type"))
    }

    private fun stubAccessValidator(): AccessTokenRequestValidator = AccessTokenRequestValidator { _, _ ->
        AccessTokenRequestResult.Failure(OAuthError("unsupported_grant_type"))
    }
}
