package id.walt.openid4vci

import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.preauthorized.requirePreAuthorizedCodeIssuer
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.commons.util.ShaUtils
import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.core.PushedAuthorizationConfig
import id.walt.openid4vci.core.TOKEN_TYPE_DPOP
import id.walt.openid4vci.core.buildOAuth2Provider
import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.dpop.DPoPConstants
import id.walt.openid4vci.dpop.DPoPProofVerifier
import id.walt.openid4vci.dpop.DefaultDPoPProofVerifier
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.pkce.PkceBinding
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeIssueRequest
import id.walt.openid4vci.repository.authorization.DefaultAuthorizationCodeRecord
import id.walt.openid4vci.repository.par.DefaultPARRecord
import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.repository.replay.ProofReplayNamespace
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.openid4vci.requests.authorization.AuthorizationRequest
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.authorization.toDefaultAuthorizationRequest
import id.walt.openid4vci.requests.credential.CredentialRequestResult
import id.walt.openid4vci.requests.notification.NotificationRequestResult
import id.walt.openid4vci.validation.NotificationRequestValidator
import id.walt.openid4vci.requests.token.AccessTokenRequestResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult
import id.walt.openid4vci.responses.token.AccessTokenResponseHttp
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.tokens.access.AccessTokenAuthorization
import id.walt.openid4vci.tokens.access.AccessTokenAuthorizationScheme
import id.walt.openid4vci.tokens.access.AccessTokenIssuer
import id.walt.openid4vci.tokens.access.AccessTokenVerifier
import id.walt.openid4vci.tokens.access.ProtectedResourceAccessTokenContext
import id.walt.openid4vci.tokens.jwt.JwtConfirmationClaims
import id.walt.openid4vci.tokens.jwt.JwtHeaderParams
import id.walt.openid4vci.tokens.jwt.JwtPayloadClaims
import id.walt.openid4vci.tokens.refresh.RefreshTokenGenerationRequest
import id.walt.openid4vci.tokens.refresh.RefreshTokenIssuer
import id.walt.openid4vci.tokens.refresh.RefreshTokenVerifier
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

class DPoPProviderTest {

    @Test
    fun `PAR accepts thumbprint proof both and neither with either token policy`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val thumbprint = key.getThumbprint()
        val frontChannelThumbprint = JWKKey.generate(KeyType.secp256r1).getThumbprint()
        for (required in listOf(false, true)) {
            val provider = buildOAuth2Provider(createTestConfig(dpopProofVerifier = dpopVerifier).copy(
                pushedAuthorizationConfig = PushedAuthorizationConfig(InMemoryPARRepository()),
                requireDpop = { required },
            ))
            for ((parameter, sendProof) in listOf(
                emptyMap<String, List<String>>() to false,
                mapOf("dpop_jkt" to listOf("")) to false,
                mapOf("dpop_jkt" to listOf(thumbprint)) to false,
                emptyMap<String, List<String>>() to true,
                mapOf("dpop_jkt" to listOf(thumbprint)) to true,
            )) {
                val pushed = assertIs<AuthorizationRequestResult.Success>(
                    provider.createPushedAuthorizationRequest(
                        parameters = authorizationForm + parameter,
                        headers = if (sendProof) proofHeader(createProof(key, PAR_ENDPOINT_URI)) else emptyMap(),
                        parEndpointUri = PAR_ENDPOINT_URI,
                    ),
                ).request
                val binding = if (sendProof || parameter["dpop_jkt"]?.single() == thumbprint) {
                    DPoPBinding.Bound(thumbprint)
                } else {
                    DPoPBinding.Unbound
                }
                assertEquals(binding, pushed.dpopBinding)
                val uri = assertIs<PushedAuthorizationResponseResult.Success>(
                    provider.createPushedAuthorizationResponse(pushed),
                ).response.requestUri
                val authorized = assertIs<AuthorizationRequestResult.Success>(
                    provider.createAuthorizationRequest(mapOf(
                        "client_id" to listOf(CLIENT_ID),
                        "request_uri" to listOf(uri),
                        "dpop_jkt" to listOf(frontChannelThumbprint),
                    )),
                ).request
                assertEquals(binding, authorized.dpopBinding)

                val tokenRequest = assertIs<AccessTokenRequestResult.Success>(
                    provider.createAccessTokenRequest(
                        authorizationCodeForm(provider.issueCode(authorized)),
                        headers = proofHeader(createProof(key, TOKEN_ENDPOINT_URI)),
                        tokenEndpointUri = TOKEN_ENDPOINT_URI,
                    ),
                ).request
                assertEquals(TOKEN_TYPE_DPOP, assertIs<AccessTokenResponseResult.Success>(
                    provider.createAccessTokenResponse(tokenRequest),
                ).response.tokenType)
            }
        }
    }

    @Test
    fun `PAR rejects malformed and conflicting bindings and checks the proof endpoint`() = runTest {
        val provider = buildOAuth2Provider(createTestConfig(dpopProofVerifier = dpopVerifier))
        val key = JWKKey.generate(KeyType.secp256r1)
        val otherThumbprint = JWKKey.generate(KeyType.secp256r1).getThumbprint()
        val parProof = createProof(key, PAR_ENDPOINT_URI)
        val emptyValues = emptyMap<String, List<String>>()
        val malformedCases = listOf(
            mapOf("dpop_jkt" to listOf("invalid")) to proofHeader(parProof),
            mapOf("dpop_jkt" to listOf(key.getThumbprint(), "")) to emptyValues,
            mapOf("dpop_jkt" to listOf(otherThumbprint)) to proofHeader(parProof),
            mapOf("dpop_jkt" to listOf(key.getThumbprint())) to proofHeader("bad-proof"),
            emptyValues to proofHeader(""),
            emptyValues to proofHeader(createProof(key, TOKEN_ENDPOINT_URI)),
            emptyValues to (proofHeader(parProof) + ("dpop" to listOf(parProof))),
        )
        for ((parameter, headers) in malformedCases) {
            val failure = assertIs<AuthorizationRequestResult.Failure>(
                provider.createPushedAuthorizationRequest(authorizationForm + parameter, headers, PAR_ENDPOINT_URI),
            )
            val http = provider.writePushedAuthorizationError(failure.error)
            assertEquals(400, http.status)
            assertEquals(JsonPrimitive(OAuthErrorCodes.INVALID_REQUEST), http.payload["error"])
            assertNull(http.payload["request_uri"])
        }
        val missingUri = assertIs<AuthorizationRequestResult.Failure>(
            provider.createPushedAuthorizationRequest(authorizationForm, proofHeader(createProof(key, PAR_ENDPOINT_URI))),
        )
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, missingUri.error.error)
    }

    @Test
    fun `direct authorization requires a canonical thumbprint when dpop_jkt is supplied`() = runTest {
        val provider = buildOAuth2Provider(createTestConfig())
        val thumbprint = JWKKey.generate(KeyType.secp256r1).getThumbprint()
        for (invalid in listOf(
            listOf(" "),
            listOf("a".repeat(42)),
            listOf("$thumbprint="),
            listOf("+" + thumbprint.drop(1)),
            listOf(thumbprint.dropLast(1) + "B"),
            listOf("", ""),
            listOf(thumbprint, thumbprint),
        )) {
            assertEquals(OAuthErrorCodes.INVALID_REQUEST, assertIs<AuthorizationRequestResult.Failure>(
                provider.createAuthorizationRequest(authorizationForm + ("dpop_jkt" to invalid)),
            ).error.error)
        }
        for ((value, binding) in listOf("" to DPoPBinding.Unbound, thumbprint to DPoPBinding.Bound(thumbprint))) {
            assertEquals(binding, assertIs<AuthorizationRequestResult.Success>(
                provider.createAuthorizationRequest(authorizationForm + ("dpop_jkt" to listOf(value))),
            ).request.dpopBinding)
        }
    }

    @Test
    fun `bound codes require the selected key and rejected exchanges issue neither token`() = runTest {
        val walletKey = JWKKey.generate(KeyType.secp256r1)
        val wrongKey = JWKKey.generate(KeyType.secp256r1)
        for (required in listOf(false, true)) {
            val accessIssuer = CapturingDPoPTokenIssuer()
            val refreshIssuer = CountingRefreshTokenIssuer()
            val provider = buildOAuth2Provider(createTestConfig(
                accessTokenIssuer = accessIssuer,
                refreshTokenIssuer = refreshIssuer,
                dpopProofVerifier = dpopVerifier,
            ).copy(requireDpop = { required }))
            val authorization = assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(
                authorizationForm + ("dpop_jkt" to listOf(walletKey.getThumbprint())),
            )).request
            for ((proof, error) in listOf(
                null to OAuthErrorCodes.INVALID_DPOP_PROOF,
                "invalid" to OAuthErrorCodes.INVALID_DPOP_PROOF,
                createProof(wrongKey, TOKEN_ENDPOINT_URI) to OAuthErrorCodes.INVALID_GRANT,
            )) {
                val parameters = authorizationCodeForm(provider.issueCode(authorization))
                assertTokenError(error, provider.exchange(parameters, proof))
                assertEquals(0, accessIssuer.issueCount)
                assertEquals(0, refreshIssuer.issueCount)
            }
            val parameters = authorizationCodeForm(provider.issueCode(authorization))
            val response = provider.exchange(parameters, createProof(walletKey, TOKEN_ENDPOINT_URI))
            assertEquals(200, response.status)
            assertEquals(JsonPrimitive(TOKEN_TYPE_DPOP), response.payload["token_type"])
            assertNotNull(response.payload["refresh_token"])
            assertDPoPToken(TOKEN_TYPE_DPOP, accessIssuer.lastClaims, walletKey)
            assertEquals(1, refreshIssuer.issueCount)
        }
    }

    @Test
    fun `mandatory DPoP validates before consuming authorization pre-authorization and refresh grants`() = runTest {
        val walletKey = JWKKey.generate(KeyType.secp256r1)
        val accessIssuer = CapturingDPoPTokenIssuer()
        val refreshIssuer = CountingRefreshTokenIssuer()
        var required = false
        val config = createTestConfig(
            accessTokenIssuer = accessIssuer,
            refreshTokenIssuer = refreshIssuer,
            dpopProofVerifier = dpopVerifier,
        ).copy(requireDpop = { required })
        val provider = buildOAuth2Provider(config)
        val authorization = assertIs<AuthorizationRequestResult.Success>(
            provider.createAuthorizationRequest(authorizationForm),
        ).request
        val bearer = provider.exchange(authorizationCodeForm(provider.issueCode(authorization)))
        assertEquals(JsonPrimitive("bearer"), bearer.payload["token_type"])
        assertNull(accessIssuer.lastClaims[JwtPayloadClaims.CONFIRMATION])

        required = true
        val preAuthorizedCode = provider.requirePreAuthorizedCodeIssuer().issue(
            PreAuthorizedCodeIssueRequest(scopes = setOf("credential"), session = DefaultSession(subject = "wallet")),
        ).code
        val grants = listOf(
            authorizationCodeForm(provider.issueCode(authorization)),
            mapOf(
                "grant_type" to listOf(GrantType.PreAuthorizedCode.value),
                "pre-authorized_code" to listOf(preAuthorizedCode),
            ),
            mapOf(
                "grant_type" to listOf(GrantType.RefreshToken.value),
                "refresh_token" to listOf(assertNotNull(bearer.payload["refresh_token"]).jsonPrimitive.content),
                "client_id" to listOf(CLIENT_ID),
            ),
        )
        for (grant in grants) {
            val accessTokensIssued = accessIssuer.issueCount
            val refreshTokensIssued = refreshIssuer.issueCount
            for (proof in listOf(null, createProof(walletKey, PAR_ENDPOINT_URI))) {
                assertTokenError(OAuthErrorCodes.INVALID_DPOP_PROOF, provider.exchange(grant, proof))
                assertEquals(accessTokensIssued, accessIssuer.issueCount)
                assertEquals(refreshTokensIssued, refreshIssuer.issueCount)
            }
            val accepted = provider.exchange(grant, createProof(walletKey, TOKEN_ENDPOINT_URI))
            assertEquals(200, accepted.status, accepted.payload.toString())
            assertEquals(JsonPrimitive(TOKEN_TYPE_DPOP), accepted.payload["token_type"])
            assertDPoPToken(TOKEN_TYPE_DPOP, accessIssuer.lastClaims, walletKey)
        }
    }

    @Test
    fun `authorization codes and authorization continuations with missing binding are rejected`() = runTest {
        val parRepository = InMemoryPARRepository()
        val config = createTestConfig().copy(pushedAuthorizationConfig = PushedAuthorizationConfig(parRepository))
        val provider = buildOAuth2Provider(config)
        val session = DefaultSession(subject = "wallet")
        val now = Clock.System.now()
        config.authorizationCodeRepository.save(AuthorizationGrant(DefaultAuthorizationCodeRecord(
            code = "legacy", clientId = CLIENT_ID, redirectUri = REDIRECT_URI, grantedScopes = emptySet(),
            grantedAudience = emptySet(), session = session, issuedAt = now, expiresAt = now + 1.minutes, pkceBinding = PkceBinding.NotUsed,
        )))
        val response = provider.exchange(authorizationCodeForm("legacy"))
        assertTokenError(OAuthErrorCodes.INVALID_GRANT, response)
        assertEquals(JsonPrimitive("Restart authorization for this code"), response.payload["error_description"])

        val oldAuthorization = assertIs<AuthorizationRequestResult.Success>(
            provider.createAuthorizationRequest(authorizationForm),
        ).request.toDefaultAuthorizationRequest().copy(dpopBinding = null)
        assertIs<AuthorizationResponseResult.Failure>(provider.createAuthorizationResponse(oldAuthorization, session))
        parRepository.save(DefaultPARRecord(
            requestId = "legacy", authorizationRequest = oldAuthorization, createdAt = now, expiresAt = now + 1.minutes,
        ))
        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(mapOf(
                "client_id" to listOf(CLIENT_ID),
                "request_uri" to listOf("urn:ietf:params:oauth:request_uri:legacy"),
            )),
        ).error.error)
    }

    @Test
    fun `a full replay repository returns a retryable error for PAR and token requests`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val repository = InMemoryProofReplayRepository(capacity = 1)
        assertTrue(repository.recordIfUnused(ProofReplayNamespace.DPOP, "occupied", NOW, NOW + 1.minutes))
        val provider = buildOAuth2Provider(createTestConfig(
            dpopProofVerifier = DefaultDPoPProofVerifier(repository, now = { NOW }),
        ).copy(pushedAuthorizationConfig = PushedAuthorizationConfig(InMemoryPARRepository())))
        val par = assertIs<AuthorizationRequestResult.Failure>(
            provider.createPushedAuthorizationRequest(authorizationForm, proofHeader(createProof(key, PAR_ENDPOINT_URI)), PAR_ENDPOINT_URI),
        )
        val pushedError = provider.writePushedAuthorizationError(par.error)
        assertEquals(503, pushedError.status)
        assertEquals(JsonPrimitive(OAuthErrorCodes.TEMPORARILY_UNAVAILABLE), pushedError.payload["error"])
        assertEquals(JsonPrimitive("DPoP proof replay cache is full"), pushedError.payload["error_description"])

        val request = assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(authorizationForm))
        val form = authorizationCodeForm(provider.issueCode(request.request))
        val tokenError = provider.exchange(form, createProof(key, TOKEN_ENDPOINT_URI))
        assertEquals(503, tokenError.status)
        assertEquals(JsonPrimitive(OAuthErrorCodes.TEMPORARILY_UNAVAILABLE), tokenError.payload["error"])
        assertEquals(JsonPrimitive("DPoP proof replay cache is full"), tokenError.payload["error_description"])
        assertEquals(200, provider.exchange(form).status)
    }

    @Test
    fun `protected resources return 503 when recording a valid proof fails`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val thumbprint = key.getPublicKey().getThumbprint()
        val unavailable = ProofReplayRepository { _, _, _, _ -> error("internal backend detail") }
        val provider = buildOAuth2Provider(createTestConfig(
            accessTokenVerifier = object : AccessTokenVerifier {
                override suspend fun verify(token: String, expectedIssuer: String?, expectedAudience: String?) =
                    buildJsonObject { put(JwtPayloadClaims.CONFIRMATION, buildJsonObject {
                        put(JwtConfirmationClaims.JWK_THUMBPRINT, thumbprint)
                    }) }
            },
            dpopProofVerifier = DefaultDPoPProofVerifier(unavailable, now = { NOW }),
        ))
        suspend fun context(endpoint: String) = ProtectedResourceAccessTokenContext(
            authorization = AccessTokenAuthorization(AccessTokenAuthorizationScheme.DPOP, ACCESS_TOKEN),
            expectedIssuer = ISSUER,
            dpopProofHeaderValues = listOf(createProof(key, endpoint, ACCESS_TOKEN)),
            targetUri = endpoint,
        )
        val credential = assertIs<CredentialRequestResult.OAuthFailure>(provider.createCredentialRequest(
            emptyMap(), accessTokenContext = context(CREDENTIAL_ENDPOINT_URI),
        )).error
        val deferred = assertIs<id.walt.openid4vci.deferred.DeferredCredentialRequestResult.OAuthFailure>(
            provider.createDeferredCredentialRequest(emptyMap(), context("$ISSUER/deferred_credential")),
        ).error
        val notification = assertIs<NotificationRequestResult.OAuthFailure>(
            provider.createNotificationRequest(emptyMap(), context("$ISSUER/notification")),
        ).error
        for (error in listOf(credential, deferred, notification)) {
            assertEquals(OAuthErrorCodes.TEMPORARILY_UNAVAILABLE, error.error)
            assertEquals("DPoP proof replay store is unavailable", error.description)
        }
        assertEquals(503, provider.writeCredentialError(credential).status)
        assertEquals(503, provider.writeDeferredCredentialError(deferred).status)
        assertEquals(503, provider.writeNotificationError(notification, AccessTokenAuthorizationScheme.DPOP).status)
    }

    private val authorizationForm = mapOf(
        "response_type" to listOf("code"),
        "client_id" to listOf(CLIENT_ID),
        "redirect_uri" to listOf(REDIRECT_URI),
        "scope" to listOf("credential"),
    )

    private fun authorizationCodeForm(code: String) = mapOf(
        "grant_type" to listOf(GrantType.AuthorizationCode.value),
        "client_id" to listOf(CLIENT_ID),
        "redirect_uri" to listOf(REDIRECT_URI),
        "code" to listOf(code),
    )

    private fun proofHeader(proof: String) = mapOf(DPoPConstants.HEADER_NAME to listOf(proof))

    private suspend fun OAuth2Provider.issueCode(request: AuthorizationRequest): String =
        assertIs<AuthorizationResponseResult.Success>(
            createAuthorizationResponse(request, DefaultSession(subject = "wallet")),
        ).response.code

    private suspend fun OAuth2Provider.exchange(
        parameters: Map<String, List<String>>,
        proof: String? = null,
    ): AccessTokenResponseHttp = when (val parsed = createAccessTokenRequest(
        parameters, proof?.let(::proofHeader).orEmpty(), tokenEndpointUri = TOKEN_ENDPOINT_URI,
    )) {
        is AccessTokenRequestResult.Failure -> writeAccessTokenError(parsed.error)
        is AccessTokenRequestResult.Success -> when (val result = createAccessTokenResponse(parsed.request)) {
            is AccessTokenResponseResult.Failure -> writeAccessTokenError(result.request, result.error)
            is AccessTokenResponseResult.Success -> writeAccessTokenResponse(result.request, result.response)
        }
    }

    private fun assertTokenError(expected: String, response: AccessTokenResponseHttp) {
        assertEquals(400, response.status)
        assertEquals(JsonPrimitive(expected), response.payload["error"])
        assertNull(response.payload["access_token"])
        assertNull(response.payload["refresh_token"])
    }

    @Test
    fun `authorization code token request binds the access token to the DPoP key`() = runTest {
        val tokenIssuer = CapturingDPoPTokenIssuer()
        val config = createTestConfig(
            accessTokenIssuer = tokenIssuer,
            dpopProofVerifier = dpopVerifier,
        )
        val provider = buildOAuth2Provider(config)
        val authorizationRequest = assertIs<AuthorizationRequestResult.Success>(
            provider.createAuthorizationRequest(
                mapOf(
                    "response_type" to listOf(ResponseType.CODE.value),
                    "client_id" to listOf("wallet-client"),
                    "redirect_uri" to listOf("https://wallet.example/callback"),
                    "scope" to listOf("openid credential"),
                ),
            ),
        ).request.withIssuer(ISSUER)
        val code = assertIs<AuthorizationResponseResult.Success>(
            provider.createAuthorizationResponse(
                authorizationRequest,
                DefaultSession(subject = "wallet-subject"),
            ),
        ).response.code
        val walletKey = JWKKey.generate(KeyType.secp256r1)

        val tokenRequest = assertIs<AccessTokenRequestResult.Success>(
            provider.createAccessTokenRequest(
                parameters = mapOf(
                    "grant_type" to listOf(GrantType.AuthorizationCode.value),
                    "client_id" to listOf("wallet-client"),
                    "code" to listOf(code),
                    "redirect_uri" to listOf("https://wallet.example/callback"),
                ),
                headers = mapOf(
                    DPoPConstants.HEADER_NAME to listOf(createProof(walletKey, TOKEN_ENDPOINT_URI)),
                ),
                tokenEndpointUri = TOKEN_ENDPOINT_URI,
            ),
        ).request.withIssuer(ISSUER)
        val tokenResponse = assertIs<AccessTokenResponseResult.Success>(
            provider.createAccessTokenResponse(tokenRequest),
        ).response

        assertDPoPToken(tokenResponse.tokenType, tokenIssuer.lastClaims, walletKey)
    }

    @Test
    fun `anonymous pre-authorized code exchange rejects a replay and accepts a fresh DPoP proof`() = runTest {
        val tokenIssuer = CapturingDPoPTokenIssuer()
        val config = createTestConfig(
            accessTokenIssuer = tokenIssuer,
            dpopProofVerifier = DefaultDPoPProofVerifier(now = { NOW }),
        )
        val provider = buildOAuth2Provider(config)
        val walletKey = JWKKey.generate(KeyType.secp256r1)

        suspend fun newGrant(): Map<String, List<String>> {
            val code = provider.requirePreAuthorizedCodeIssuer().issue(
                PreAuthorizedCodeIssueRequest(
                    scopes = setOf("credential"),
                    audience = setOf(ISSUER),
                    session = DefaultSession(subject = "wallet-subject"),
                ),
            ).code
            return mapOf(
                "grant_type" to listOf(GrantType.PreAuthorizedCode.value),
                "pre-authorized_code" to listOf(code),
            )
        }

        suspend fun assertBoundToken(response: AccessTokenResponseHttp) {
            assertEquals(200, response.status, response.payload.toString())
            assertDPoPToken(response.payload.getValue("token_type").jsonPrimitive.content, tokenIssuer.lastClaims, walletKey)
        }

        val firstProof = createProof(walletKey, TOKEN_ENDPOINT_URI)
        assertBoundToken(provider.exchange(newGrant(), firstProof))

        val secondGrant = newGrant()
        assertTokenError(OAuthErrorCodes.INVALID_DPOP_PROOF, provider.exchange(secondGrant, firstProof))
        assertEquals(1, tokenIssuer.issueCount)
        assertBoundToken(provider.exchange(secondGrant, createProof(walletKey, TOKEN_ENDPOINT_URI)))
    }

    @Test
    fun `a DPoP verifier dependency failure returns a correlated protocol error`() = runTest {
        val config = createTestConfig(dpopProofVerifier = DPoPProofVerifier {
            throw IllegalStateException("test DPoP diagnostic")
        })
        val provider = buildOAuth2Provider(config)
        val code = provider.requirePreAuthorizedCodeIssuer().issue(PreAuthorizedCodeIssueRequest(
            scopes = setOf("credential"), audience = setOf(ISSUER), session = DefaultSession(subject = "subject"),
        )).code
        val result = provider.createAccessTokenRequest(
            parameters = mapOf("grant_type" to listOf(GrantType.PreAuthorizedCode.value), "pre-authorized_code" to listOf(code)),
            headers = mapOf(DPoPConstants.HEADER_NAME to listOf("proof")), tokenEndpointUri = TOKEN_ENDPOINT_URI,
        )
        val failure = assertIs<AccessTokenRequestResult.Failure>(result)
        assertEquals("invalid_dpop_proof", failure.error.error)
        val description = failure.error.description.orEmpty()
        assertTrue(description.matches(Regex("""DPoP proof could not be verified \(errorId=[0-9a-f-]{36}\)""")), description)
    }

    @Test
    fun `credential request rejects an access token presented with another wallet key`() = runTest {
        val walletOneKey = JWKKey.generate(KeyType.secp256r1)
        val walletTwoKey = JWKKey.generate(KeyType.secp256r1)
        val accessTokenVerifier = object : AccessTokenVerifier {
            override suspend fun verify(
                token: String,
                expectedIssuer: String?,
                expectedAudience: String?,
            ): JsonObject = buildJsonObject {
                put(JwtPayloadClaims.CONFIRMATION, buildJsonObject {
                    put(JwtConfirmationClaims.JWK_THUMBPRINT, walletTwoKey.getPublicKey().getThumbprint())
                })
            }
        }
        val provider = buildOAuth2Provider(
            createTestConfig(
                accessTokenVerifier = accessTokenVerifier,
                dpopProofVerifier = dpopVerifier,
            ),
        )
        val proof = createProof(
            key = walletOneKey,
            targetUri = CREDENTIAL_ENDPOINT_URI,
            accessToken = ACCESS_TOKEN,
        )

        val failure = assertIs<CredentialRequestResult.OAuthFailure>(
            provider.createCredentialRequest(
                parameters = emptyMap(),
                accessTokenContext = ProtectedResourceAccessTokenContext(
                    authorization = AccessTokenAuthorization(
                        scheme = AccessTokenAuthorizationScheme.DPOP,
                        token = ACCESS_TOKEN,
                    ),
                    expectedIssuer = ISSUER,
                    dpopProofHeaderValues = listOf(proof),
                    targetUri = CREDENTIAL_ENDPOINT_URI,
                ),
            ),
        )
        val response = provider.writeCredentialError(failure.error)

        assertEquals(OAuthErrorCodes.INVALID_TOKEN, failure.error.error)
        assertEquals(401, response.status)
        assertEquals("no-store", response.headers["Cache-Control"])
        assertTrue(response.headers["WWW-Authenticate"]?.startsWith(TOKEN_TYPE_DPOP) == true)
    }

    @Test
    fun `credential request accepts an access token presented with its bound wallet key`() = runTest {
        val walletKey = JWKKey.generate(KeyType.secp256r1)
        val accessTokenVerifier = object : AccessTokenVerifier {
            override suspend fun verify(
                token: String,
                expectedIssuer: String?,
                expectedAudience: String?,
            ): JsonObject = buildJsonObject {
                put(JwtPayloadClaims.CONFIRMATION, buildJsonObject {
                    put(JwtConfirmationClaims.JWK_THUMBPRINT, walletKey.getPublicKey().getThumbprint())
                })
            }
        }
        val provider = buildOAuth2Provider(
            createTestConfig(
                accessTokenVerifier = accessTokenVerifier,
                dpopProofVerifier = dpopVerifier,
            ),
        )
        val proof = createProof(
            key = walletKey,
            targetUri = CREDENTIAL_ENDPOINT_URI,
            accessToken = ACCESS_TOKEN,
        )

        val result = provider.createCredentialRequest(
            parameters = mapOf("credential_configuration_id" to listOf("identity_credential")),
            accessTokenContext = ProtectedResourceAccessTokenContext(
                authorization = AccessTokenAuthorization(
                    scheme = AccessTokenAuthorizationScheme.DPOP,
                    token = ACCESS_TOKEN,
                ),
                expectedIssuer = ISSUER,
                dpopProofHeaderValues = listOf(proof),
                targetUri = CREDENTIAL_ENDPOINT_URI,
            ),
        )

        assertIs<CredentialRequestResult.Success>(result)
    }

    @Test
    fun `deferred polling verifies the current access token and deferred endpoint DPoP binding`() = runTest {
        val walletKey = JWKKey.generate(KeyType.secp256r1)
        val otherKey = JWKKey.generate(KeyType.secp256r1)
        var verified = 0
        val provider = buildOAuth2Provider(createTestConfig(
            accessTokenVerifier = object : AccessTokenVerifier {
                override suspend fun verify(token: String, expectedIssuer: String?, expectedAudience: String?): JsonObject {
                    verified++
                    require(token in setOf(ACCESS_TOKEN, "refreshed-token"))
                    return buildJsonObject {
                        put(JwtPayloadClaims.CONFIRMATION, buildJsonObject {
                            put(JwtConfirmationClaims.JWK_THUMBPRINT, walletKey.getPublicKey().getThumbprint())
                        })
                    }
                }
            }, dpopProofVerifier = dpopVerifier,
        ))
        val endpoint = "$ISSUER/deferred_credential"
        suspend fun poll(token: String, proof: String) = provider.createDeferredCredentialRequest(
            mapOf("transaction_id" to listOf("transaction")),
            ProtectedResourceAccessTokenContext(AccessTokenAuthorization(AccessTokenAuthorizationScheme.DPOP, token),
                expectedIssuer = ISSUER, dpopProofHeaderValues = listOf(proof), targetUri = endpoint),
        )
        assertIs<id.walt.openid4vci.deferred.DeferredCredentialRequestResult.Success>(poll(ACCESS_TOKEN, createProof(walletKey, endpoint, ACCESS_TOKEN)))
        assertIs<id.walt.openid4vci.deferred.DeferredCredentialRequestResult.Success>(poll("refreshed-token", createProof(walletKey, endpoint, "refreshed-token")))
        assertIs<id.walt.openid4vci.deferred.DeferredCredentialRequestResult.OAuthFailure>(poll("invalid", createProof(walletKey, endpoint, "invalid")))
        assertIs<id.walt.openid4vci.deferred.DeferredCredentialRequestResult.OAuthFailure>(poll(ACCESS_TOKEN, createProof(otherKey, endpoint, ACCESS_TOKEN)))
        assertIs<id.walt.openid4vci.deferred.DeferredCredentialRequestResult.OAuthFailure>(poll(ACCESS_TOKEN, createProof(walletKey, CREDENTIAL_ENDPOINT_URI, ACCESS_TOKEN)))
        assertIs<id.walt.openid4vci.deferred.DeferredCredentialRequestResult.OAuthFailure>(poll("refreshed-token", createProof(walletKey, endpoint, ACCESS_TOKEN)))
        assertEquals(6, verified)
    }

    @Test
    fun `notification request rejects an access token presented with another wallet key`() = runTest {
        val walletOneKey = JWKKey.generate(KeyType.secp256r1)
        val walletTwoKey = JWKKey.generate(KeyType.secp256r1)
        val accessTokenVerifier = object : AccessTokenVerifier {
            override suspend fun verify(
                token: String,
                expectedIssuer: String?,
                expectedAudience: String?,
            ): JsonObject = buildJsonObject {
                put(JwtPayloadClaims.CONFIRMATION, buildJsonObject {
                    put(JwtConfirmationClaims.JWK_THUMBPRINT, walletTwoKey.getPublicKey().getThumbprint())
                })
            }
        }
        val provider = buildOAuth2Provider(
            createTestConfig(
                accessTokenVerifier = accessTokenVerifier,
                dpopProofVerifier = dpopVerifier,
            ).copy(notificationRequestValidator = NotificationRequestValidator {
                error("Notification parameters must not be validated when DPoP binding fails")
            }),
        )
        val proof = createProof(
            key = walletOneKey,
            targetUri = "https://issuer.example/notification",
            accessToken = ACCESS_TOKEN,
        )

        val failure = assertIs<NotificationRequestResult.OAuthFailure>(
            provider.createNotificationRequest(
                parameters = emptyMap(),
                accessTokenContext = ProtectedResourceAccessTokenContext(
                    authorization = AccessTokenAuthorization(
                        scheme = AccessTokenAuthorizationScheme.DPOP,
                        token = ACCESS_TOKEN,
                    ),
                    expectedIssuer = ISSUER,
                    dpopProofHeaderValues = listOf(proof),
                    targetUri = "https://issuer.example/notification",
                ),
            ),
        )
        val response = provider.writeNotificationError(failure.error, AccessTokenAuthorizationScheme.DPOP)

        assertEquals(OAuthErrorCodes.INVALID_TOKEN, failure.error.error)
        assertEquals(401, response.status)
        assertEquals("no-store", response.headers["Cache-Control"])
        assertTrue(response.headers["WWW-Authenticate"]?.startsWith(TOKEN_TYPE_DPOP) == true)
    }

    @Test
    fun `notification request accepts an access token presented with its bound wallet key`() = runTest {
        val walletKey = JWKKey.generate(KeyType.secp256r1)
        val accessTokenVerifier = object : AccessTokenVerifier {
            override suspend fun verify(
                token: String,
                expectedIssuer: String?,
                expectedAudience: String?,
            ): JsonObject = buildJsonObject {
                put(JwtPayloadClaims.CONFIRMATION, buildJsonObject {
                    put(JwtConfirmationClaims.JWK_THUMBPRINT, walletKey.getPublicKey().getThumbprint())
                })
            }
        }
        val provider = buildOAuth2Provider(
            createTestConfig(
                accessTokenVerifier = accessTokenVerifier,
                dpopProofVerifier = dpopVerifier,
            ),
        )
        val proof = createProof(
            key = walletKey,
            targetUri = "https://issuer.example/notification",
            accessToken = ACCESS_TOKEN,
        )

        val result = provider.createNotificationRequest(
            parameters = mapOf("notification_id" to listOf("notification"), "event" to listOf("credential_accepted")),
            accessTokenContext = ProtectedResourceAccessTokenContext(
                authorization = AccessTokenAuthorization(
                    scheme = AccessTokenAuthorizationScheme.DPOP,
                    token = ACCESS_TOKEN,
                ),
                expectedIssuer = ISSUER,
                dpopProofHeaderValues = listOf(proof),
                targetUri = "https://issuer.example/notification",
            ),
        )

        assertIs<NotificationRequestResult.Success>(result)
    }

    private suspend fun assertDPoPToken(
        tokenType: String,
        claims: Map<String, Any?>,
        walletKey: JWKKey,
    ) {
        assertEquals(TOKEN_TYPE_DPOP, tokenType)
        val confirmation = assertIs<Map<*, *>>(claims[JwtPayloadClaims.CONFIRMATION])
        assertEquals(
            walletKey.getPublicKey().getThumbprint(),
            confirmation[JwtConfirmationClaims.JWK_THUMBPRINT],
        )
    }

    private suspend fun createProof(
        key: JWKKey,
        targetUri: String,
        accessToken: String? = null,
    ): String = key.signJws(
        buildJsonObject {
            put(JwtPayloadClaims.JWT_ID, Uuid.random().toString())
            put(DPoPConstants.HTTP_METHOD_CLAIM, "POST")
            put(DPoPConstants.HTTP_URI_CLAIM, targetUri)
            put(JwtPayloadClaims.ISSUED_AT, NOW.epochSeconds)
            accessToken?.let {
                put(DPoPConstants.ACCESS_TOKEN_HASH_CLAIM, ShaUtils.calculateSha256Base64Url(it))
            }
        }.toString().encodeToByteArray(),
        headers = mapOf(
            JwtHeaderParams.TYPE to JsonPrimitive(DPoPConstants.JWT_TYPE),
            JwtHeaderParams.JSON_WEB_KEY to key.getPublicKey().exportJWKObject(),
        ),
    )

    private class CapturingDPoPTokenIssuer : AccessTokenIssuer {
        var issueCount = 0
            private set
        var lastClaims: Map<String, Any?> = emptyMap()
            private set

        override suspend fun issue(claims: Map<String, Any?>): String {
            issueCount++
            lastClaims = claims
            return ACCESS_TOKEN
        }
    }

    private class CountingRefreshTokenIssuer(
        private val delegate: TestRefreshTokenIssuer = TestRefreshTokenIssuer(),
    ) : RefreshTokenIssuer by delegate, RefreshTokenVerifier by delegate {
        var issueCount = 0
            private set

        override suspend fun issue(request: RefreshTokenGenerationRequest): String {
            issueCount++
            return delegate.issue(request)
        }
    }

    private companion object {
        const val CLIENT_ID = "wallet-client"
        const val REDIRECT_URI = "https://wallet.example/callback"
        const val PAR_ENDPOINT_URI = "https://issuer.example/par"
        val NOW = Instant.fromEpochSeconds(1_800_000_000)
        val dpopVerifier = DefaultDPoPProofVerifier(now = { NOW })
        const val ISSUER = "https://issuer.example"
        const val TOKEN_ENDPOINT_URI = "$ISSUER/token"
        const val CREDENTIAL_ENDPOINT_URI = "$ISSUER/credential"
        const val ACCESS_TOKEN = "client-two-access-token"
    }
}
