@file:Suppress("DEPRECATION")

package id.walt.openid4vci

import id.walt.openid4vci.preauthorized.requirePreAuthorizedCodeIssuer
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vci.clientauth.*
import id.walt.openid4vci.clientauth.attestation.*
import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeService
import id.walt.openid4vci.clientauth.attestation.challenge.JwtAttestationChallengeService
import id.walt.openid4vci.clientauth.attestation.verifier.*
import id.walt.openid4vci.core.*
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeIssueRequest
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.repository.replay.ProofReplayNamespace
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.token.AccessTokenRequestResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.tokens.jwt.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class AttestationChallengeFlowTest {
    @Test
    fun `same challenge authenticates PAR code redemption and refresh with retry recovery`() = runTest {
        val fixture = Fixture().apply { initialize() }
        val provider = fixture.provider
        val parameters = mapOf(
            "response_type" to listOf("code"), "client_id" to listOf("wallet"),
            "redirect_uri" to listOf("https://wallet.example/callback"), "scope" to listOf("openid"),
        )
        val parFailure = assertIs<AuthorizationRequestResult.Failure>(provider.createPushedAuthorizationRequest(parameters, fixture.headers()))
        fixture.assertChallengeError(parFailure.error)
        val challenge = fixture.challenge()
        val par = assertIs<AuthorizationRequestResult.Success>(provider.createPushedAuthorizationRequest(parameters, fixture.headers(challenge))).request
        val pushed = assertIs<PushedAuthorizationResponseResult.Success>(provider.createPushedAuthorizationResponse(par)).response
        val authorization = assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(mapOf(
            "client_id" to listOf("wallet"), "request_uri" to listOf(pushed.requestUri),
        ))).request.withIssuer(fixture.issuer)
        val code = assertIs<AuthorizationResponseResult.Success>(provider.createAuthorizationResponse(authorization, DefaultSession(subject = "holder"))).response.code
        val tokenParameters = mapOf(
            "grant_type" to listOf(GrantType.AuthorizationCode.value), "code" to listOf(code),
            "client_id" to listOf("wallet"), "redirect_uri" to parameters.getValue("redirect_uri"),
        )
        fixture.assertChallengeError(assertIs<AccessTokenRequestResult.Failure>(provider.createAccessTokenRequest(tokenParameters, fixture.headers())).error)
        // The PAR challenge is still usable, even after an error supplied a different one.
        val token = fixture.redeem(tokenParameters, challenge)
        val refreshToken = assertNotNull(token.refreshToken)
        val signature = fixture.config.refreshTokenIssuer.signature(refreshToken)
        val originalRecord = assertNotNull(fixture.config.refreshTokenRepository.get(signature))
        val refreshParameters = mapOf(
            "grant_type" to listOf(GrantType.RefreshToken.value),
            "refresh_token" to listOf(refreshToken), "client_id" to listOf("wallet"),
        )

        val unauthenticatedProvider = buildOAuth2Provider(createTestConfig(
            refreshTokenIssuer = fixture.config.refreshTokenIssuer,
            refreshTokenVerifier = fixture.config.refreshTokenVerifier,
            refreshTokenRepository = fixture.config.refreshTokenRepository,
        ).copy(authorizationCodeRepository = fixture.config.authorizationCodeRepository))
        val missing = assertIs<AccessTokenRequestResult.Success>(
            unauthenticatedProvider.createAccessTokenRequest(refreshParameters),
        ).request.withIssuer(fixture.issuer)
        assertEquals("invalid_client", assertIs<AccessTokenResponseResult.Failure>(
            unauthenticatedProvider.createAccessTokenResponse(missing),
        ).error.error)

        val otherKey = JWKKey.generate(KeyType.secp256r1)
        val mismatched = assertIs<AccessTokenRequestResult.Success>(
            provider.createAccessTokenRequest(refreshParameters, fixture.headers(challenge, otherKey)),
        ).request.withIssuer(fixture.issuer)
        assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(
            provider.createAccessTokenResponse(mismatched),
        ).error.error)

        repeat(2) {
            assertEquals(refreshToken, fixture.redeem(refreshParameters, challenge).refreshToken)
            assertEquals(originalRecord, fixture.config.refreshTokenRepository.get(signature))
        }
        fixture.time += 301.seconds
        val expired = assertIs<AccessTokenRequestResult.Failure>(provider.createAccessTokenRequest(refreshParameters, fixture.headers(challenge)))
        val replacement = fixture.assertChallengeError(expired.error)
        assertEquals(refreshToken, fixture.redeem(refreshParameters, replacement).refreshToken)
    }

    @Test
    fun `adding client attestation to an existing DPoP grant requires a new grant`() = runTest {
        val fixture = Fixture().apply { initialize() }
        val originalConfig = createTestConfig(
            refreshTokenIssuer = fixture.config.refreshTokenIssuer,
            refreshTokenVerifier = fixture.config.refreshTokenVerifier,
            refreshTokenRepository = fixture.config.refreshTokenRepository,
        )
        val originalProvider = buildOAuth2Provider(originalConfig)
        val code = originalProvider.requirePreAuthorizedCodeIssuer().issue(PreAuthorizedCodeIssueRequest(
            session = DefaultSession(subject = "holder"),
        )).code
        val initial = assertIs<AccessTokenRequestResult.Success>(originalProvider.createAccessTokenRequest(mapOf(
            "grant_type" to listOf(GrantType.PreAuthorizedCode.value),
            "pre-authorized_code" to listOf(code),
            "client_id" to listOf("wallet"),
        ))).request.withIssuer(fixture.issuer).withDpopJwkThumbprint("original-dpop-key")
        val response = assertIs<AccessTokenResponseResult.Success>(originalProvider.createAccessTokenResponse(initial))
        val token = assertNotNull(response.response.refreshToken)
        val signature = fixture.config.refreshTokenIssuer.signature(token)
        val original = assertNotNull(fixture.config.refreshTokenRepository.get(signature))
        assertEquals("original-dpop-key", original.dpopJwkThumbprint)

        val attested = assertIs<AccessTokenRequestResult.Success>(fixture.provider.createAccessTokenRequest(
            mapOf("grant_type" to listOf(GrantType.RefreshToken.value), "refresh_token" to listOf(token), "client_id" to listOf("wallet")),
            fixture.headers(fixture.challenge()),
        )).request.withIssuer(fixture.issuer).withDpopJwkThumbprint(original.dpopJwkThumbprint)
        val rejected = assertIs<AccessTokenResponseResult.Failure>(fixture.provider.createAccessTokenResponse(attested))
        assertEquals("invalid_grant", rejected.error.error)
        assertEquals("A new grant is required to add client attestation to a DPoP-bound refresh token", rejected.error.description)
        assertEquals(original, fixture.config.refreshTokenRepository.get(signature))
    }

    @Test
    fun `expired attested refresh token rejects a fresh proof`() = runTest {
        val fixture = Fixture().apply { initialize() }
        val session = DefaultSession(subject = "holder")
            .withExpiresAt(TokenType.REFRESH_TOKEN, Clock.System.now() - 1.seconds)
        val code = fixture.provider.requirePreAuthorizedCodeIssuer().issue(PreAuthorizedCodeIssueRequest(
            clientId = "wallet", session = session,
        )).code
        val challenge = fixture.challenge()
        val initial = fixture.redeem(
            mapOf(
                "grant_type" to listOf(GrantType.PreAuthorizedCode.value),
                "pre-authorized_code" to listOf(code),
                "client_id" to listOf("wallet"),
            ),
            challenge,
        )
        val parameters = mapOf(
            "grant_type" to listOf(GrantType.RefreshToken.value),
            "refresh_token" to listOf(assertNotNull(initial.refreshToken)), "client_id" to listOf("wallet"),
        )
        val request = assertIs<AccessTokenRequestResult.Success>(
            fixture.provider.createAccessTokenRequest(parameters, fixture.headers(challenge)),
        ).request.withIssuer(fixture.issuer)
        assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(
            fixture.provider.createAccessTokenResponse(request),
        ).error.error)
    }

    @Test
    fun `preauthorized grant survives missing expired and rotated challenges`() = runTest {
        val fixture = Fixture().apply { initialize() }
        val code = fixture.provider.requirePreAuthorizedCodeIssuer().issue(PreAuthorizedCodeIssueRequest(
            clientId = "wallet", session = DefaultSession(subject = "holder"),
        )).code
        val parameters = mapOf("grant_type" to listOf(GrantType.PreAuthorizedCode.value), "pre-authorized_code" to listOf(code), "client_id" to listOf("wallet"))
        var challenge = fixture.assertChallengeError(assertIs<AccessTokenRequestResult.Failure>(fixture.provider.createAccessTokenRequest(parameters, fixture.headers())).error)
        fixture.time += 301.seconds
        challenge = fixture.assertChallengeError(assertIs<AccessTokenRequestResult.Failure>(fixture.provider.createAccessTokenRequest(parameters, fixture.headers(challenge))).error)
        fixture.tokenKey = JWKKey.generate(KeyType.secp256r1)
        challenge = fixture.assertChallengeError(assertIs<AccessTokenRequestResult.Failure>(fixture.provider.createAccessTokenRequest(parameters, fixture.headers(challenge))).error)
        assertTrue(fixture.redeem(parameters, challenge).accessToken.isNotBlank())
    }

    @Test
    fun `challenges are issuer bound even with a shared signing key`() = runTest {
        val fixture = Fixture().apply { initialize() }
        val first = fixture.challenge()
        fixture.issuer = "https://second.example"
        val code = fixture.provider.requirePreAuthorizedCodeIssuer().issue(PreAuthorizedCodeIssueRequest(
            clientId = "wallet", session = DefaultSession(subject = "holder"),
        )).code
        val parameters = mapOf("grant_type" to listOf(GrantType.PreAuthorizedCode.value), "pre-authorized_code" to listOf(code), "client_id" to listOf("wallet"))
        fixture.assertChallengeError(assertIs<AccessTokenRequestResult.Failure>(
            fixture.provider.createAccessTokenRequest(parameters, fixture.headers(first)),
        ).error)
        val second = fixture.challenge()
        assertTrue(fixture.redeem(parameters, second).accessToken.isNotBlank())
    }

    @Test
    fun `replay claim includes a clock skew margin after proof expiry`() = runTest {
        val fixture = Fixture()
        val proofKey = JWKKey.generate(KeyType.secp256r1)
        val jwtId = "refresh-proof"
        val expectedKey = ShaUtils.calculateSha256Base64Url(
            Json.encodeToString(listOf(fixture.issuer, proofKey.getPublicKey().getThumbprint(), jwtId)),
        )
        val deadlines = mutableListOf<Instant>()
        fixture.initialize(ProofReplayRepository { namespace, replayKey, now, retainUntil ->
            assertEquals(ProofReplayNamespace.CLIENT_ATTESTATION_POP, namespace)
            assertEquals(expectedKey, replayKey)
            assertEquals(fixture.time, now)
            deadlines += retainUntil
            true
        })
        val code = fixture.provider.requirePreAuthorizedCodeIssuer().issue(PreAuthorizedCodeIssueRequest(
            clientId = "wallet",
            session = DefaultSession(subject = "holder"),
        )).code
        val parameters = mapOf(
            "grant_type" to listOf(GrantType.PreAuthorizedCode.value),
            "pre-authorized_code" to listOf(code),
            "client_id" to listOf("wallet"),
        )

        val headers = fixture.headers(fixture.challenge(), proofKey, jwtId)
        assertIs<AccessTokenRequestResult.Success>(fixture.provider.createAccessTokenRequest(parameters, headers))

        val proofExpiresAt = Instant.fromEpochSeconds(fixture.time.epochSeconds + 300 + 60 + 1)
        assertEquals(proofExpiresAt + 60.seconds, deadlines.single())
    }

    @Test
    fun `slower verifier rejects a claimed proof on its last accepted second`() = runTest {
        val fixture = Fixture().apply { initialize() }
        val repository = InMemoryProofReplayRepository()
        val fast = fixture.authenticationMethod(repository, { fixture.time + 60.seconds })
        val slow = fixture.authenticationMethod(repository, { fixture.time })
        suspend fun verify(method: AttestationBasedClientAuthenticationMethod, headers: Map<String, List<String>>) =
            method.authenticate(ClientAuthenticationEndpoint.TOKEN, emptyMap(), headers, ClientAuthenticationContext(fixture.issuer))

        val original = fixture.headers()
        val unused = fixture.headers()
        assertIs<ClientAuthenticationResult.Authenticated>(verify(fast, original))

        // At the last accepted second on the slow replica, the fast replica sweeps the shared store.
        fixture.time += 360.seconds
        assertIs<ClientAuthenticationResult.Authenticated>(verify(fast, fixture.headers()))
        assertIs<ClientAuthenticationResult.Authenticated>(verify(slow, unused))
        val duplicate = assertIs<ClientAuthenticationResult.Failure>(verify(slow, original))
        assertEquals("invalid_client", duplicate.error.error)
        assertEquals("Client attestation PoP has already been used", duplicate.error.description)
    }

    @Test
    fun `authentication rejects an attestation that expires while claiming a fresh proof`() = runTest {
        val fixture = Fixture()
        fixture.initialize(ProofReplayRepository { _, _, _, _ ->
            fixture.time += 1.seconds
            true
        })
        val headers = fixture.headers(fixture.challenge(), attestationExpiresAt = fixture.time.epochSeconds - 60)
        val result = fixture.provider.createAccessTokenRequest(
            mapOf("grant_type" to listOf(GrantType.RefreshToken.value), "client_id" to listOf("wallet")),
            headers,
        )
        val failure = assertIs<AccessTokenRequestResult.Failure>(result)
        assertEquals("invalid_client", failure.error.error)
        assertEquals("Client attestation is outside its validity window", failure.error.description)
    }

    private class Fixture {
        var issuer = "https://issuer.example"
        var time = Clock.System.now()
        lateinit var tokenKey: JWKKey
        private lateinit var instanceKey: JWKKey
        private lateinit var attester: JWKKey
        val config = createTestConfig()
        lateinit var provider: OAuth2Provider
        lateinit var challenges: JwtAttestationChallengeService

        suspend fun initialize(
            proofReplayRepository: ProofReplayRepository = InMemoryProofReplayRepository(),
        ) {
            tokenKey = JWKKey.generate(KeyType.secp256r1)
            instanceKey = JWKKey.generate(KeyType.secp256r1)
            attester = JWKKey.generate(KeyType.secp256r1)
            challenges = JwtAttestationChallengeService(JwtSigningKeyResolver { tokenKey }, JwtVerificationKeyResolver { tokenKey.getPublicKey() }, now = { time })
            val method = authenticationMethod(proofReplayRepository, { time }, challenges)
            val serviceConfig = ClientAuthenticationServiceConfig(listOf(method), ClientAuthenticationEndpoint.entries.associateWith { setOf(method.name) })
            provider = buildOAuth2Provider(config.copy(
                clientAuthenticationServiceResolver = ClientAuthenticationServiceResolver { _, _, _ ->
                    ClientAuthenticationServiceResolution(serviceConfig, ClientAuthenticationContext(issuer))
                },
                pushedAuthorizationConfig = PushedAuthorizationConfig(InMemoryPARRepository()),
            ))
        }

        fun authenticationMethod(
            repository: ProofReplayRepository,
            clock: () -> Instant,
            challengeService: AttestationChallengeService? = null,
        ) = AttestationBasedClientAuthenticationMethod(
            attestationVerifier = KeyBasedClientAttestationVerifier { _, _ -> listOf(attester.getPublicKey()) },
            proofReplayRepository = repository,
            challengeService = challengeService,
            clock = clock,
        )

        suspend fun challenge(): String = challenges.issue(issuer)

        suspend fun headers(
            challenge: String? = null,
            proofKey: JWKKey = instanceKey,
            jwtId: String = Uuid.random().toString(),
            attestationExpiresAt: Long = time.epochSeconds + 3600,
        ): Map<String, List<String>> {
            val jwk = buildJsonObject {
                proofKey.getPublicKey().exportJWKObject().forEach { (name, value) -> put(name, value) }
                // A renewed attestation can label the same public key differently.
                put("kid", Uuid.random().toString())
            }
            val attestation = attester.signJws(buildJsonObject {
                put("sub", "wallet")
                put("exp", attestationExpiresAt)
                putJsonObject("cnf") { put("jwk", jwk) }
            }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive(ClientAttestationJwtTypes.CLIENT_ATTESTATION)))
            val pop = proofKey.signJws(buildJsonObject {
                put("aud", issuer)
                put("iat", time.epochSeconds)
                put("jti", jwtId)
                challenge?.let { put("challenge", it) }
            }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive(ClientAttestationJwtTypes.CLIENT_ATTESTATION_POP)))
            return mapOf(ClientAttestationHeaders.CLIENT_ATTESTATION to listOf(attestation), ClientAttestationHeaders.CLIENT_ATTESTATION_POP to listOf(pop))
        }

        fun assertChallengeError(error: id.walt.openid4vci.errors.OAuthError): String {
            assertEquals("use_attestation_challenge", error.error)
            return assertNotNull(error.responseHeaders[ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE])
        }

        suspend fun redeem(parameters: Map<String, List<String>>, challenge: String): id.walt.openid4vci.responses.token.AccessTokenResponse {
            val request = assertIs<AccessTokenRequestResult.Success>(provider.createAccessTokenRequest(parameters, headers(challenge))).request.withIssuer(issuer)
            val response = assertIs<AccessTokenResponseResult.Success>(provider.createAccessTokenResponse(request)).response
            assertNull(provider.writeAccessTokenResponse(request, response).headers[ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE])
            return response
        }
    }
}
