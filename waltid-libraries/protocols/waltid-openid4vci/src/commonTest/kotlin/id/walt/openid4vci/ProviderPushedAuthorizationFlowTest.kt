package id.walt.openid4vci

import id.walt.openid4vci.core.DefaultOAuth2Provider
import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.core.TOKEN_TYPE_BEARER
import id.walt.openid4vci.core.TOKEN_TYPE_DPOP
import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.dpop.DPoPConstants
import id.walt.openid4vci.dpop.VerifiedDPoPProof
import id.walt.openid4vci.handlers.endpoints.authorization.AuthorizationEndpointHandler
import id.walt.openid4vci.handlers.endpoints.par.PushedAuthorizationEndpointHandler
import id.walt.openid4vci.handlers.granttypes.authorizationcode.AuthorizationCodeAuthorizationEndpoint
import id.walt.openid4vci.handlers.granttypes.authorizationcode.AuthorizationCodeTokenEndpoint
import id.walt.openid4vci.handlers.par.PushedAuthorizationRequestEndpointHandler
import id.walt.openid4vci.responses.par.PushedAuthorizationResponse
import id.walt.openid4vci.core.buildOAuth2Provider
import id.walt.openid4vci.clientauth.AuthenticatedClient
import id.walt.openid4vci.clientauth.ClientAuthenticationServiceConfig
import id.walt.openid4vci.clientauth.ClientAuthenticationContext
import id.walt.openid4vci.clientauth.ClientAuthenticationEndpoint
import id.walt.openid4vci.clientauth.ClientAuthenticationMethod
import id.walt.openid4vci.clientauth.ClientAuthenticationMethods
import id.walt.openid4vci.clientauth.ClientAuthenticationResult
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.repository.par.DefaultPARRecord
import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.repository.par.PARRecord
import id.walt.openid4vci.repository.par.PARRepository
import id.walt.openid4vci.resolvers.RegisteredRedirectUri
import id.walt.openid4vci.validation.AuthorizationRequestValidator
import id.walt.openid4vci.validation.DefaultAuthorizationRequestValidator
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.token.AccessTokenRequestResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import id.walt.openid4vci.core.PushedAuthorizationConfig
import id.walt.openid4vci.requests.authorization.*
import kotlinx.serialization.json.*

class ProviderPushedAuthorizationFlowTest {

    @Test
    fun `custom handlers preserve DPoP binding when delegating authorization and PAR`() = runTest {
        val validator = DefaultAuthorizationRequestValidator()
        val store = InMemoryPARRepository()
        val parRecords = object : PARRepository by store {
            override suspend fun save(record: PARRecord) {
                store.save(object : PARRecord by record {
                    override val authorizationRequest = CustomAuthorizationRequest(record.authorizationRequest, "stored-extension-state")
                })
            }
        }
        val thumbprint = "A".repeat(43)
        val config = createTestConfig(
            authorizationRequestValidator = AuthorizationRequestValidator { parameters ->
                val request = assertIs<AuthorizationRequestResult.Success>(validator.validate(parameters)).request
                AuthorizationRequestResult.Success(CustomAuthorizationRequest(request, "extension-state"))
            },
            dpopProofVerifier = { VerifiedDPoPProof(thumbprint) },
        ).copy(pushedAuthorizationConfig = PushedAuthorizationConfig(parRecords))

        val authorizationHandler = AuthorizationCodeAuthorizationEndpoint(config.authorizationCodeRepository)
        val authorized = mutableListOf<CustomAuthorizationRequest>()
        config.authorizationEndpointHandlers.append(object : AuthorizationEndpointHandler {
            override suspend fun handleAuthorizationEndpointRequest(
                authorizationRequest: AuthorizationRequest,
                session: Session,
            ): AuthorizationResponseResult {
                val model = authorizationRequest.originalRequest()
                if (model is CustomAuthorizationRequest) authorized += model
                return authorizationHandler.handleAuthorizationEndpointRequest(authorizationRequest, session)
            }
        })

        val parHandler = PushedAuthorizationRequestEndpointHandler(parRecords)
        val pushed = mutableListOf<CustomAuthorizationRequest>()
        config.pushedAuthorizationEndpointHandlers.append(object : PushedAuthorizationEndpointHandler {
            override suspend fun handlePushedAuthorizationEndpointRequest(
                authorizationRequest: AuthorizationRequest,
            ): PushedAuthorizationResponseResult {
                pushed += assertIs<CustomAuthorizationRequest>(authorizationRequest.originalRequest())
                return parHandler.handlePushedAuthorizationEndpointRequest(authorizationRequest)
            }
        })
        config.tokenEndpointHandlers.appendForGrant(
            grantType = GrantType.AuthorizationCode,
            handler = AuthorizationCodeTokenEndpoint(
                codeRepository = config.authorizationCodeRepository,
                accessTokenIssuer = config.accessTokenIssuer,
                refreshTokenRepository = config.refreshTokenRepository,
                refreshTokenIssuer = config.refreshTokenIssuer,
            ),
        )
        val provider = DefaultOAuth2Provider(config)

        suspend fun exchangeCode(
            request: AuthorizationRequest,
            headers: Map<String, List<String>>,
        ): AccessTokenResponseResult {
            val authorization = assertIs<AuthorizationResponseResult.Success>(
                provider.createAuthorizationResponse(request, DefaultSession(subject = "wallet-user")),
            ).response
            val tokenRequest = assertIs<AccessTokenRequestResult.Success>(
                provider.createAccessTokenRequest(
                    parameters = mapOf(
                        "grant_type" to listOf(GrantType.AuthorizationCode.value),
                        "code" to listOf(authorization.code),
                        "client_id" to listOf(request.client.id),
                        "redirect_uri" to listOf(authorization.redirectUri),
                    ),
                    headers = headers,
                    tokenEndpointUri = "https://issuer.example/token",
                ),
            ).request
            return provider.createAccessTokenResponse(tokenRequest)
        }

        for (binding in listOf(DPoPBinding.Unbound, DPoPBinding.Bound(thumbprint))) {
            val parameters = validPushedParameters() + if (binding is DPoPBinding.Bound) {
                mapOf("dpop_jkt" to listOf(binding.jwkThumbprint))
            } else {
                emptyMap()
            }
            val direct = assertIs<AuthorizationRequestResult.Success>(
                provider.createAuthorizationRequest(parameters)
            ).request.withIssuer("https://issuer.example")

            suspend fun resumePar(): AuthorizationRequest {
                val parRequest = assertIs<AuthorizationRequestResult.Success>(
                    provider.createPushedAuthorizationRequest(parameters)
                ).request
                val par = assertIs<PushedAuthorizationResponseResult.Success>(provider.createPushedAuthorizationResponse(parRequest))
                assertEquals(binding, par.request.dpopBinding)
                val resumed = assertIs<AuthorizationRequestResult.Success>(
                    provider.createAuthorizationRequest(
                        mapOf(
                            "client_id" to parameters.getValue("client_id"),
                            "request_uri" to listOf(par.response.requestUri),
                        ),
                    ),
                ).request.withIssuer("https://issuer.example").withDpopBinding(binding)
                assertEquals(binding, resumed.dpopBinding)
                assertEquals(par.response.requestUri.substringAfterLast(':'), resumed.pushedRequestId)
                assertEquals(resumed.pushedRequestId, resumed.toDefaultAuthorizationRequest().pushedRequestId)
                assertEquals("stored-extension-state", assertIs<CustomAuthorizationRequest>(resumed.originalRequest()).customState)
                return resumed
            }

            val tokenHeaders = if (binding is DPoPBinding.Bound) {
                mapOf(DPoPConstants.HEADER_NAME to listOf("wallet-proof"))
            } else {
                emptyMap()
            }
            val expectedTokenType = if (binding is DPoPBinding.Bound) TOKEN_TYPE_DPOP else TOKEN_TYPE_BEARER
            for (authorize in listOf<suspend () -> AuthorizationRequest>({ direct }, { resumePar() })) {
                if (binding is DPoPBinding.Bound) {
                    val missingProof = assertIs<AccessTokenResponseResult.Failure>(exchangeCode(authorize(), emptyMap()))
                    assertEquals(OAuthErrorCodes.INVALID_DPOP_PROOF, missingProof.error.error)
                }
                val token = assertIs<AccessTokenResponseResult.Success>(exchangeCode(authorize(), tokenHeaders))
                assertEquals(expectedTokenType, token.response.tokenType)
            }
        }

        assertEquals(mapOf("extension-state" to 3, "stored-extension-state" to 3),
            authorized.groupingBy { it.customState }.eachCount())
        assertEquals(List(6) { "https://issuer.example" }, authorized.map { it.issClaim })
        assertEquals(List(3) { "extension-state" }, pushed.map { it.customState })
    }

    private data class CustomAuthorizationRequest(
        val request: AuthorizationRequest,
        val customState: String,
    ) : AuthorizationRequest by request {
        override fun withIssuer(issClaim: String?): AuthorizationRequest =
            copy(request = request.withIssuer(issClaim))

        override fun withAuthenticatedClient(authenticatedClient: AuthenticatedClient?): AuthorizationRequest =
            copy(request = request.withAuthenticatedClient(authenticatedClient))
    }

    @Test
    fun `direct authorization completes without PAR configuration or PAR storage access`() = runTest {
        val unavailableRepository = object : PARRepository {
            override suspend fun get(requestId: String, now: Instant): PARRecord? = error("Unexpected PAR lookup")

            override suspend fun save(record: PARRecord) = error("Direct authorization must not save PAR")

            override suspend fun consume(requestId: String, now: kotlin.time.Instant): PARRecord? =
                error("Direct authorization must not consume PAR")
        }
        for (parConfig in listOf(null, PushedAuthorizationConfig(unavailableRepository))) {
            val provider = buildOAuth2Provider(createTestConfig().copy(pushedAuthorizationConfig = parConfig))
            val parameters = validPushedParameters()
            val request = assertIs<AuthorizationRequestResult.Success>(
                provider.createAuthorizationRequest(parameters)
            ).request.withIssuer("https://issuer.example")
            val authorization = assertIs<AuthorizationResponseResult.Success>(
                provider.createAuthorizationResponse(request, DefaultSession(subject = "wallet-user"))
            ).response
            assertEquals("state-123", authorization.state)

            val tokenRequest = assertIs<AccessTokenRequestResult.Success>(
                provider.createAccessTokenRequest(mapOf(
                    "grant_type" to listOf(GrantType.AuthorizationCode.value),
                    "client_id" to parameters.getValue("client_id"),
                    "redirect_uri" to parameters.getValue("redirect_uri"),
                    "code" to listOf(authorization.code),
                ))
            ).request.withIssuer("https://issuer.example")
            val token = assertIs<AccessTokenResponseResult.Success>(
                provider.createAccessTokenResponse(tokenRequest)
            ).response
            assertTrue(token.accessToken.isNotBlank())
        }
    }

    @Test
    fun `invalid PAR references cannot fall back to direct authorization in any configuration`() = runTest {
        for (required in listOf<Boolean?>(null, false, true)) {
            val provider = buildOAuth2Provider(createTestConfig().copy(
                pushedAuthorizationConfig = required?.let {
                    PushedAuthorizationConfig(InMemoryPARRepository(), enforcePushedAuthorizationRequests = { it })
                },
            ))
            for (requestUri in listOf(
                "urn:ietf:params:oauth:request_uri:missing",
                "urn:ietf:params:oauth:request_uri:",
                "https://wallet.example/request",
            )) {
                val error = assertIs<AuthorizationRequestResult.Failure>(
                    provider.createAuthorizationRequest(
                        validPushedParameters() + ("request_uri" to listOf(requestUri))
                    )
                ).error
                assertEquals(
                    if (required == true && requestUri.startsWith("https://")) OAuthErrorCodes.INVALID_REQUEST
                    else OAuthErrorCodes.INVALID_REQUEST_URI,
                    error.error,
                )
            }
        }
    }

    @Test
    fun `PAR revalidates stored parameters and preserves the complete serialized request`() = runTest {
        val validatedParameters = mutableListOf<Map<String, List<String>>>()
        val delegate = DefaultAuthorizationRequestValidator()
        val storage = InMemoryPARRepository()
        val repository = object : PARRepository by storage {
            override suspend fun save(record: PARRecord) {
                assertEquals(mapOf(
                    "client_id" to "auth-param-client",
                    "client_authentication_method" to ClientAuthenticationMethods.CLIENT_SECRET_POST,
                ), record.clientMetadata)
                val encoded = Json.encodeToString(record as DefaultPARRecord)
                storage.save(Json.decodeFromString<DefaultPARRecord>(encoded))
            }

        }
        val provider = buildOAuth2Provider(createTestConfig(
            authorizationRequestValidator = AuthorizationRequestValidator { parameters ->
                validatedParameters += parameters
                val parsed = assertIs<AuthorizationRequestResult.Success>(delegate.validate(parameters)).request
                    .toDefaultAuthorizationRequest().copy(
                        requestedAudience = setOf("requested-audience"), grantedAudience = setOf("granted-audience"),
                        grantedScopes = setOf("credential"), handledResponseTypes = setOf("code"),
                        issClaim = "https://issuer.example", responseMode = ResponseMode.FRAGMENT,
                        defaultResponseMode = ResponseMode.FRAGMENT,
                        authorizationDetails = listOf(AuthorizationDetail(
                            type = "openid_credential", credentialConfigurationId = "credential",
                        )),
                    )
                AuthorizationRequestResult.Success(object : AuthorizationRequest by parsed {})
            },
        ).copy(
            pushedAuthorizationConfig = PushedAuthorizationConfig(repository, enforcePushedAuthorizationRequests = { true }),
            clientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(
                methods = listOf(AcceptingClientSecretPostAuthenticationMethod),
                methodsByEndpoint = mapOf(ClientAuthenticationEndpoint.PUSHED_AUTHORIZATION to
                    setOf(ClientAuthenticationMethods.CLIENT_SECRET_POST)),
            ),
        ))
        val parameters = validPushedParameters("auth-param-client") + mapOf(
            "code_challenge" to listOf("a".repeat(43)), "code_challenge_method" to listOf("S256"),
            "issuer_state" to listOf("offer-state"), "client_secret" to listOf("secret-value"),
        )
        val pushed = assertIs<AuthorizationRequestResult.Success>(provider.createPushedAuthorizationRequest(parameters)).request
        val response = assertIs<PushedAuthorizationResponseResult.Success>(provider.createPushedAuthorizationResponse(pushed)).response
        val restored = assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(mapOf(
            "client_id" to listOf("auth-param-client"), "request_uri" to listOf(response.requestUri),
            "redirect_uri" to listOf("https://attacker.example"), "scope" to listOf("tampered"),
            "state" to listOf("tampered"), "code_challenge" to listOf("tampered"),
        ))).request

        assertEquals(pushed.toDefaultAuthorizationRequest().copy(requestForm = parameters - "client_secret", pushedRequestId = PushedAuthorizationResponse.extractRequestId(response.requestUri)), restored)
        assertEquals(listOf(parameters, parameters - "client_secret"), validatedParameters)
        assertIs<AuthorizationResponseResult.Success>(provider.createAuthorizationResponse(restored, DefaultSession(subject = "wallet")))
        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(mapOf(
                "client_id" to listOf("auth-param-client"), "request_uri" to listOf(response.requestUri),
            ))
        ).error.error)
        assertEquals(2, validatedParameters.size)
    }

    @Test
    fun `PAR redemption rejects a request disallowed by changed authorization policy`() = runTest {
        for (required in listOf(false, true)) {
            var clientAllowed = true
            val delegate = DefaultAuthorizationRequestValidator()
            val policyError = OAuthError(OAuthErrorCodes.UNAUTHORIZED_CLIENT, "Client is no longer allowed")
            val provider = buildOAuth2Provider(createTestConfig(
                authorizationRequestValidator = AuthorizationRequestValidator { parameters ->
                    if (clientAllowed) delegate.validate(parameters)
                    else AuthorizationRequestResult.Failure(policyError)
                },
            ).copy(
                pushedAuthorizationConfig = PushedAuthorizationConfig(
                    InMemoryPARRepository(), enforcePushedAuthorizationRequests = { required },
                ),
            ))
            val pushedResponse = pushAuthorizationRequest(provider, validPushedParameters())
            val authorizationParameters = mapOf(
                "client_id" to listOf("demo-client"), "request_uri" to listOf(pushedResponse.requestUri),
            )

            clientAllowed = false
            assertEquals(policyError, assertIs<AuthorizationRequestResult.Failure>(
                provider.createAuthorizationRequest(authorizationParameters)
            ).error)

            clientAllowed = true
            assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, assertIs<AuthorizationRequestResult.Failure>(
                provider.createAuthorizationRequest(authorizationParameters)
            ).error.error)
        }
    }

    @Test
    fun `PAR redemption rechecks issuer state with the configured validator`() = runTest {
        var issuerStateActive = true
        val stateError = OAuthError(OAuthErrorCodes.INVALID_REQUEST, "issuer_state is no longer active")
        val provider = buildOAuth2Provider(createTestConfig(
            issuerStateValidator = { issuerState, request ->
                assertEquals("offer-state", issuerState)
                assertEquals("demo-client", request.client.id)
                if (issuerStateActive) null else stateError
            },
        ).copy(pushedAuthorizationConfig = PushedAuthorizationConfig(InMemoryPARRepository())))
        val pushedResponse = pushAuthorizationRequest(
            provider, validPushedParameters() + ("issuer_state" to listOf("offer-state")),
        )

        issuerStateActive = false
        assertEquals(stateError, assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(mapOf(
                "client_id" to listOf("demo-client"), "request_uri" to listOf(pushedResponse.requestUri),
                "issuer_state" to listOf("tampered-state"),
            ))
        ).error)
    }

    @Test
    fun `provider stores PAR and resolves request_uri through authorization endpoint`() = runTest {
        val provider = buildParProvider()
        val pushedParameters = mapOf(
            "response_type" to listOf(ResponseType.CODE.value),
            "client_id" to listOf("demo-client"),
            "redirect_uri" to listOf("https://openid4vci.walt.id/callback"),
            "scope" to listOf("openid credential"),
            "state" to listOf("state-123"),
        )

        val pushedRequest = assertIs<AuthorizationRequestResult.Success>(
            provider.createPushedAuthorizationRequest(pushedParameters)
        ).request
        val pushedResponse = assertIs<PushedAuthorizationResponseResult.Success>(
            provider.createPushedAuthorizationResponse(pushedRequest)
        ).response

        assertTrue(pushedResponse.requestUri.startsWith("urn:ietf:params:oauth:request_uri:"))
        assertEquals(90, pushedResponse.expiresIn)

        val authorizeRequest = assertIs<AuthorizationRequestResult.Success>(
            provider.createAuthorizationRequest(
                mapOf(
                    "client_id" to listOf("demo-client"),
                    "request_uri" to listOf(pushedResponse.requestUri),
                )
            )
        ).request

        assertEquals(pushedParameters, authorizeRequest.requestForm)

        val secondVisit = assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(mapOf(
            "client_id" to listOf("demo-client"), "request_uri" to listOf(pushedResponse.requestUri),
        ))).request
        val completions = listOf(authorizeRequest, secondVisit).map { request ->
            async(Dispatchers.Default) { provider.createAuthorizationResponse(request, DefaultSession(subject = "subject")) }
        }.awaitAll()
        assertEquals(1, completions.filterIsInstance<AuthorizationResponseResult.Success>().size)
        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, completions.filterIsInstance<AuthorizationResponseResult.Failure>().single().error.error)

        val replay = assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(
                mapOf(
                    "client_id" to listOf("demo-client"),
                    "request_uri" to listOf(pushedResponse.requestUri),
                )
            )
        )
        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, replay.error.error)
    }

    @Test
    fun `provider rejects request_uri at PAR endpoint`() = runTest {
        val provider = buildParProvider()

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createPushedAuthorizationRequest(
                mapOf(
                    "response_type" to listOf(ResponseType.CODE.value),
                    "client_id" to listOf("demo-client"),
                    "request_uri" to listOf("urn:ietf:params:oauth:request_uri:nested"),
                )
            )
        )

        assertEquals(OAuthErrorCodes.INVALID_REQUEST, result.error.error)
    }

    @Test
    fun `provider rejects authorize request when PAR client_id does not match`() = runTest {
        val provider = buildParProvider()
        val pushedResponse = pushAuthorizationRequest(
            provider = provider,
            parameters = validPushedParameters(clientId = "original-client"),
        )

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(
                mapOf(
                    "client_id" to listOf("different-client"),
                    "request_uri" to listOf(pushedResponse.requestUri),
                )
            )
        )

        assertEquals(OAuthErrorCodes.INVALID_REQUEST, result.error.error)
        assertEquals(AuthorizationRequestResult.Failure.Reason.PAR_CLIENT_MISMATCH, result.reason)
        assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(mapOf(
            "client_id" to listOf("original-client"), "request_uri" to listOf(pushedResponse.requestUri),
        )))
    }

    @Test
    fun `provider rejects invalid request_uri`() = runTest {
        val provider = buildParProvider()

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(
                mapOf(
                    "client_id" to listOf("demo-client"),
                    "request_uri" to listOf("https://client.example/request/123"),
                )
            )
        )

        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, result.error.error)
        assertEquals(AuthorizationRequestResult.Failure.Reason.OTHER, result.reason)
    }

    @Test
    fun `provider rejects request_uri when PAR is not configured`() = runTest {
        val provider = buildOAuth2Provider(createTestConfig())

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(
                mapOf(
                    "client_id" to listOf("demo-client"),
                    "request_uri" to listOf("urn:ietf:params:oauth:request_uri:missing-config"),
                )
            )
        )

        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, result.error.error)
    }

    @Test
    fun `provider returns server error when PAR endpoint is used without PAR configuration`() = runTest {
        val provider = buildOAuth2Provider(createTestConfig())
        val pushedRequest = assertIs<AuthorizationRequestResult.Success>(
            provider.createPushedAuthorizationRequest(validPushedParameters())
        ).request

        val result = assertIs<PushedAuthorizationResponseResult.Failure>(
            provider.createPushedAuthorizationResponse(pushedRequest)
        )

        assertEquals(OAuthErrorCodes.SERVER_ERROR, result.error.error)
        assertEquals("Pushed authorization requests are not configured", result.error.description)
    }

    @Test
    fun `provider rejects expired request_uri`() = runTest {
        val repository = InMemoryPARRepository()
        val provider = buildParProvider(repository)
        val parameters = validPushedParameters(clientId = "expired-client")
        val now = Clock.System.now()

        repository.save(
            DefaultPARRecord(
                requestId = "expired-request",
                authorizationRequest = assertIs<AuthorizationRequestResult.Success>(
                    provider.createPushedAuthorizationRequest(parameters)
                ).request.toDefaultAuthorizationRequest(),
                createdAt = now - 2.seconds,
                expiresAt = now - 1.seconds,
            )
        )

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(
                mapOf(
                    "client_id" to listOf("expired-client"),
                    "request_uri" to listOf("urn:ietf:params:oauth:request_uri:expired-request"),
                )
            )
        )

        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, result.error.error)
        assertEquals(AuthorizationRequestResult.Failure.Reason.PAR_REQUEST_UNAVAILABLE, result.reason)
    }

    @Test
    fun `provider preserves pushed authorization parameters`() = runTest {
        val provider = buildParProvider()
        val pushedParameters = validPushedParameters(clientId = "multi-client") +
            ("scope" to listOf("openid credential"))

        val pushedResponse = pushAuthorizationRequest(provider, pushedParameters)
        val authorizeRequest = assertIs<AuthorizationRequestResult.Success>(
            provider.createAuthorizationRequest(
                mapOf(
                    "client_id" to listOf("multi-client"),
                    "request_uri" to listOf(pushedResponse.requestUri),
                )
            )
        ).request

        assertEquals(listOf("openid credential"), authorizeRequest.requestForm["scope"])
    }

    @Test
    fun `provider enforces pushed authorization requests when configured`() = runTest {
        val provider = buildParProvider(enforcePushedAuthorizationRequests = true)
        val parameters = validPushedParameters(clientId = "required-par-client")

        val directAuthorize = assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(parameters)
        )
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, directAuthorize.error.error)
        assertEquals(AuthorizationRequestResult.Failure.Reason.PAR_REQUIRED, directAuthorize.reason)

        val pushedResponse = pushAuthorizationRequest(provider, parameters)
        val authorizeRequest = assertIs<AuthorizationRequestResult.Success>(
            provider.createAuthorizationRequest(
                mapOf(
                    "client_id" to listOf("required-par-client"),
                    "request_uri" to listOf(pushedResponse.requestUri),
                )
            )
        ).request

        assertEquals(parameters, authorizeRequest.requestForm)
    }

    @Test
    fun `authenticated rejection preserves only direct state and rechecks policy and registration`() = runTest {
        val state = " wallet +&%=é "
        val parameters = validPushedParameters() + ("state" to listOf(state))
        val callback = parameters.getValue("redirect_uri").single()
        val registration = RegisteredRedirectUri(callback, "https://issuer.example")
        var current: RegisteredRedirectUri? = registration
        var required = true
        var lookups = 0
        val provider = buildOAuth2Provider(createTestConfig().copy(
            issuerStateValidator = { _, _ -> null },
            pushedAuthorizationConfig = PushedAuthorizationConfig(
                repository = InMemoryPARRepository(),
                registeredRedirectUriResolver = { clientId ->
                    assertEquals("demo-client", clientId)
                    lookups++
                    current
                },
                enforcePushedAuthorizationRequests = { required },
            ),
        ))
        suspend fun reject(form: Map<String, List<String>>) =
            assertIs<AuthorizationRequestResult.Failure>(provider.createAuthorizationRequest(form))

        assertNull(reject(parameters + ("redirect_uri" to listOf("$callback/"))).pendingError)
        assertNull(reject(parameters + ("state" to listOf("first", "second"))).pendingError)
        val direct = reject(parameters)
        assertEquals(400, provider.writeAuthorizationError(direct.error).status)
        val pending = assertNotNull(direct.pendingError)
        val response = provider.writeAuthenticatedAuthorizationError(pending)
        assertEquals(303, response.status)
        assertEquals(callback, response.redirectUri?.substringBefore('?'))
        assertEquals(registration.issuer, response.parameters["iss"])
        assertEquals("no-store", response.headers["Cache-Control"])
        assertEquals("no-cache", response.headers["Pragma"])
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, response.parameters["error"])
        assertEquals(state, response.parameters["state"])
        val noState = assertNotNull(reject(parameters - "state").pendingError)
        assertNull(provider.writeAuthenticatedAuthorizationError(noState).parameters["state"])
        for (replacement in listOf(null, registration.copy(uri = "$callback/"), registration.copy(issuer = "https://other.example"))) {
            current = replacement
            assertEquals(400, provider.writeAuthenticatedAuthorizationError(pending).status)
        }
        current = registration
        required = false
        val before = lookups
        assertEquals(400, provider.writeAuthenticatedAuthorizationError(pending).status)
        assertEquals(before, lookups)
    }

    @Test
    fun `custom PAR registrations require a valid callback and preserve the exact URI`() = runTest {
        val issuer = "https://issuer.example"
        var callback = "HTTPS://Wallet.Example:443/Case%2fSensitive"
        val provider = buildOAuth2Provider(createTestConfig().copy(
            issuerStateValidator = { _, _ -> null },
            pushedAuthorizationConfig = PushedAuthorizationConfig(
                repository = InMemoryPARRepository(),
                registeredRedirectUriResolver = { RegisteredRedirectUri(callback, issuer) },
                enforcePushedAuthorizationRequests = { true },
            ),
        ))
        suspend fun reject(uri: String) = assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(validPushedParameters() + ("redirect_uri" to listOf(uri))),
        )

        assertNull(reject("https://wallet.example/Case%2FSensitive").pendingError)
        val pending = assertNotNull(reject(callback).pendingError)
        assertEquals(callback, provider.writeAuthenticatedAuthorizationError(pending).redirectUri?.substringBefore('?'))

        for (invalid in listOf(
            "http://wallet.example/cb", "https://user@wallet.example/cb", "https://wallet.example/cb?query",
            "https://wallet.example/cb#fragment", "https://[fe80::1%25eth0]/cb",
        )) {
            callback = invalid
            val failure = reject(invalid)
            assertNull(failure.pendingError, invalid)
            assertEquals(400, provider.writeAuthorizationError(failure.error).status)

            // An error stored before a policy change must also pass today's callback rules.
            val stored = PendingAuthorizationError(failure.reason, "demo-client", invalid, issuer, "wallet-state")
            val response = provider.writeAuthenticatedAuthorizationError(stored)
            assertEquals(400, response.status)
            assertNull(response.redirectUri)
            assertNull(response.headers["Location"])
        }
    }

    @Test
    fun `optional PAR never looks up an error callback even for unavailable and wrong client requests`() = runTest {
        val provider = buildOAuth2Provider(createTestConfig().copy(
            issuerStateValidator = { _, _ -> null },
            pushedAuthorizationConfig = PushedAuthorizationConfig(
                repository = InMemoryPARRepository(),
                registeredRedirectUriResolver = { error("Optional PAR looked up a registration") },
            ),
        ))
        val pushed = pushAuthorizationRequest(provider, validPushedParameters())
        for (uri in listOf(pushed.requestUri, pushed.requestUri + "-unknown")) {
            val form = validPushedParameters("other") + ("request_uri" to listOf(uri))
            val failure = assertIs<AuthorizationRequestResult.Failure>(provider.createAuthorizationRequest(form))
            assertNull(failure.pendingError)
            assertEquals(400, provider.writeAuthorizationError(failure.error).status)
        }
    }

    @Test
    fun `provider strips endpoint-only client authentication parameters before storing PAR`() = runTest {
        val provider = buildParProvider(
            clientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(
                methods = listOf(AcceptingClientSecretPostAuthenticationMethod),
                methodsByEndpoint = mapOf(
                    ClientAuthenticationEndpoint.PUSHED_AUTHORIZATION to
                        setOf(ClientAuthenticationMethods.CLIENT_SECRET_POST),
                ),
            ),
        )
        val pushedParameters = validPushedParameters(clientId = "auth-param-client") +
            mapOf(
                "client_secret" to listOf("secret-value"),
            )

        val pushedResponse = pushAuthorizationRequest(provider, pushedParameters)
        val authorizeRequest = assertIs<AuthorizationRequestResult.Success>(
            provider.createAuthorizationRequest(
                mapOf(
                    "client_id" to listOf("auth-param-client"),
                    "request_uri" to listOf(pushedResponse.requestUri),
                )
            )
        ).request

        assertEquals(null, authorizeRequest.requestForm["client_secret"])
        assertEquals("auth-param-client", authorizeRequest.requestForm["client_id"]?.singleOrNull())
    }

    @Test
    fun `provider ignores client authentication parameters when PAR client authentication is disabled`() = runTest {
        val repository = InMemoryPARRepository()
        val provider = buildParProvider(repository)

        val result = assertIs<AuthorizationRequestResult.Success>(
            provider.createPushedAuthorizationRequest(
                validPushedParameters(clientId = "ignored-auth-client") +
                    mapOf(
                        "client_secret" to listOf("secret-value"),
                    )
            )
        )

        assertEquals(null, result.request.authenticatedClient)
        val pushed = assertIs<PushedAuthorizationResponseResult.Success>(provider.createPushedAuthorizationResponse(result.request))
        val id = assertNotNull(PushedAuthorizationResponse.extractRequestId(pushed.response.requestUri))
        assertTrue(assertNotNull(repository.consume(id, Clock.System.now())).clientMetadata.isEmpty())
    }

    @Test
    fun `provider rejects non-configured client authentication method at PAR endpoint`() = runTest {
        val provider = buildParProvider(
            clientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(
                methodsByEndpoint = mapOf(
                    ClientAuthenticationEndpoint.PUSHED_AUTHORIZATION to
                        setOf(ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH),
                ),
            ),
        )

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createPushedAuthorizationRequest(
                validPushedParameters(clientId = "unsupported-auth-client") +
                    mapOf(
                        "client_secret" to listOf("secret-value"),
                    )
            )
        )

        assertEquals(OAuthErrorCodes.INVALID_CLIENT, result.error.error)
        assertEquals(
            "Client authentication method 'client_secret_post' is not allowed for this endpoint",
            result.error.description,
        )
    }

    @Test
    fun `provider rejects unauthenticated PAR when endpoint client authentication methods are configured`() = runTest {
        val provider = buildParProvider(
            clientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(
                methods = listOf(AcceptingClientSecretPostAuthenticationMethod),
                methodsByEndpoint = mapOf(
                    ClientAuthenticationEndpoint.PUSHED_AUTHORIZATION to
                        setOf(ClientAuthenticationMethods.CLIENT_SECRET_POST),
                ),
            ),
        )

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createPushedAuthorizationRequest(validPushedParameters(clientId = "auth-param-client"))
        )

        assertEquals(OAuthErrorCodes.INVALID_CLIENT, result.error.error)
        assertEquals("Client authentication is required for this endpoint", result.error.description)
    }

    @Test
    fun `provider authenticates PAR client before rejecting request_uri`() = runTest {
        val provider = buildParProvider(
            clientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(
                methods = listOf(AcceptingClientSecretPostAuthenticationMethod),
                methodsByEndpoint = mapOf(
                    ClientAuthenticationEndpoint.PUSHED_AUTHORIZATION to
                        setOf(ClientAuthenticationMethods.CLIENT_SECRET_POST),
                ),
            ),
        )

        val result = assertIs<AuthorizationRequestResult.Failure>(
            provider.createPushedAuthorizationRequest(
                validPushedParameters() +
                    ("request_uri" to listOf("urn:ietf:params:oauth:request_uri:nested"))
            )
        )

        assertEquals(OAuthErrorCodes.INVALID_CLIENT, result.error.error)
        assertEquals("Client authentication is required for this endpoint", result.error.description)
    }

    @Test
    fun `provider writes PAR responses with no-store headers`() = runTest {
        val provider = buildParProvider()
        val pushedRequest = assertIs<AuthorizationRequestResult.Success>(
            provider.createPushedAuthorizationRequest(validPushedParameters())
        ).request
        val pushedResponse = assertIs<PushedAuthorizationResponseResult.Success>(
            provider.createPushedAuthorizationResponse(pushedRequest)
        ).response

        val httpResponse = provider.writePushedAuthorizationResponse(pushedRequest, pushedResponse)

        assertEquals("no-store", httpResponse.headers["Cache-Control"])
        assertEquals("no-cache", httpResponse.headers["Pragma"])
    }

    @Test
    fun `dynamic policy is evaluated on each authorization and failures fail closed`() = runTest {
        var required = false
        var broken = false
        val policy = PushedAuthorizationConfig(
            repository = InMemoryPARRepository(),
            enforcePushedAuthorizationRequests = {
                check(!broken) { "Configuration unavailable" }
                required
            },
        )
        val provider = buildOAuth2Provider(createTestConfig().copy(pushedAuthorizationConfig = policy))
        assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(validPushedParameters()))
        val pushedResponse = pushAuthorizationRequest(provider, validPushedParameters())
        required = true
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(validPushedParameters())
        ).error.error)
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(mapOf("client_id" to listOf("demo-client"), "request_uri" to listOf("https://example/request")))
        ).error.error)
        assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(mapOf(
            "client_id" to listOf("demo-client"), "request_uri" to listOf(pushedResponse.requestUri),
        )))
        required = false
        assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(validPushedParameters()))
        broken = true
        assertFailsWith<IllegalStateException> { provider.createAuthorizationRequest(validPushedParameters()) }
    }

    @Test
    fun `duplicate PAR references including blank values cannot bypass checks`() = runTest {
        val provider = buildParProvider(enforcePushedAuthorizationRequests = true)
        val uri = pushAuthorizationRequest(provider, validPushedParameters()).requestUri
        for (parameters in listOf(
            mapOf("client_id" to listOf("demo-client"), "request_uri" to listOf(uri, "")),
            mapOf("client_id" to listOf("demo-client", ""), "request_uri" to listOf(uri)),
        )) {
            assertEquals(OAuthErrorCodes.INVALID_REQUEST, assertIs<AuthorizationRequestResult.Failure>(
                provider.createAuthorizationRequest(parameters)
            ).error.error)
        }
        assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(
            mapOf("client_id" to listOf("demo-client"), "request_uri" to listOf(uri))
        ))
    }

    @Test
    fun `concrete snapshot serializes every declared request field`() = runTest {
        val parameters = validPushedParameters() + mapOf(
            "code_challenge" to listOf("a".repeat(43)), "code_challenge_method" to listOf("S256"),
            "issuer_state" to listOf("offer"),
        )
        val parsed = assertIs<AuthorizationRequestResult.Success>(buildParProvider().createAuthorizationRequest(parameters)).request
        val complete = parsed.toDefaultAuthorizationRequest().copy(
            pushedRequestId = "accepted-par",
            requestedAt = Instant.parse("2026-01-01T00:00:00Z"),
            handledResponseTypes = setOf("code"), grantedScopes = setOf("openid"),
            requestedAudience = setOf("requested"), grantedAudience = setOf("granted"),
            issClaim = "https://issuer.example", responseMode = ResponseMode.FRAGMENT,
            defaultResponseMode = ResponseMode.FRAGMENT,
            authorizationDetails = listOf(AuthorizationDetail(type = "openid_credential", credentialConfigurationId = "credential")),
            authenticatedClient = AuthenticatedClient("demo-client", "test", true,
                claims = buildJsonObject { put("claim", "value") }),
        )
        val custom = object : AuthorizationRequest by complete {}
        val snapshot = custom.toDefaultAuthorizationRequest()
        assertEquals(complete, snapshot)
        val encoded = Json.encodeToString(snapshot)
        assertEquals(complete.requestedAt.toString(), Json.parseToJsonElement(encoded).jsonObject["requestedAt"]?.jsonPrimitive?.content)
        assertEquals(complete, Json.decodeFromString<DefaultAuthorizationRequest>(encoded))
    }

    @Test
    fun `PAR requires the caller to supply redirect_uri even with a registered callback`() = runTest {
        val parameters = validPushedParameters()
        val registered = assertIs<AuthorizationRequestResult.Success>(
            DefaultAuthorizationRequestValidator().validate(parameters),
        ).request.toDefaultAuthorizationRequest().copy(redirectUri = null)
        var saves = 0
        val repository = object : PARRepository by InMemoryPARRepository() {
            override suspend fun save(record: PARRecord) { saves++ }
        }
        val provider = buildOAuth2Provider(createTestConfig(
            authorizationRequestValidator = AuthorizationRequestValidator { submitted ->
                AuthorizationRequestResult.Success(registered.copy(
                    redirectUri = submitted["redirect_uri"]?.singleOrNull(),
                    requestForm = submitted,
                ))
            },
        ).copy(pushedAuthorizationConfig = PushedAuthorizationConfig(repository)))

        val callback = parameters.getValue("redirect_uri").single()
        val invalidForms = listOf(
            parameters - "redirect_uri",
            parameters + ("redirect_uri" to listOf(" ")),
            parameters + ("redirect_uri" to listOf(callback, callback)),
        )
        for (form in invalidForms) {
            val failure = assertIs<AuthorizationRequestResult.Failure>(provider.createPushedAuthorizationRequest(form))
            assertEquals(OAuthErrorCodes.INVALID_REQUEST, failure.error.error)

            val direct = assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(form))
            val response = assertIs<PushedAuthorizationResponseResult.Failure>(provider.createPushedAuthorizationResponse(direct.request))
            assertEquals(OAuthErrorCodes.INVALID_REQUEST, response.error.error)
            assertEquals(0, saves)
        }
    }

    private fun buildParProvider(
        repository: PARRepository = InMemoryPARRepository(),
        enforcePushedAuthorizationRequests: Boolean = false,
        clientAuthenticationServiceConfig: ClientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(),
    ) =
        buildOAuth2Provider(
            createTestConfig().copy(
                pushedAuthorizationConfig = PushedAuthorizationConfig(
                    repository = repository,
                    enforcePushedAuthorizationRequests = { enforcePushedAuthorizationRequests },
                ),
                clientAuthenticationServiceConfig = clientAuthenticationServiceConfig,
            )
        )

    private fun validPushedParameters(clientId: String = "demo-client"): Map<String, List<String>> =
        mapOf(
            "response_type" to listOf(ResponseType.CODE.value),
            "client_id" to listOf(clientId),
            "redirect_uri" to listOf("https://openid4vci.walt.id/callback"),
            "scope" to listOf("openid credential"),
            "state" to listOf("state-123"),
        )

    private object AcceptingClientSecretPostAuthenticationMethod : ClientAuthenticationMethod {
        override val name: String = ClientAuthenticationMethods.CLIENT_SECRET_POST

        @Suppress("UNUSED_PARAMETER")
        override suspend fun authenticate(
            endpoint: ClientAuthenticationEndpoint,
            parameters: Map<String, List<String>>,
            headers: Map<String, List<String>>,
            context: ClientAuthenticationContext,
        ): ClientAuthenticationResult =
            ClientAuthenticationResult.Authenticated(
                AuthenticatedClient(
                    id = "auth-param-client",
                    authenticationMethod = name,
                )
            )
    }

    private suspend fun pushAuthorizationRequest(
        provider: OAuth2Provider,
        parameters: Map<String, List<String>>,
    ) = assertIs<PushedAuthorizationResponseResult.Success>(
        provider.createPushedAuthorizationResponse(
            assertIs<AuthorizationRequestResult.Success>(
                provider.createPushedAuthorizationRequest(parameters)
            ).request
        )
    ).response
}
