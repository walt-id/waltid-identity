package id.walt.openid4vci

import id.walt.openid4vci.tokens.access.AccessTokenIssuer
import id.walt.openid4vci.core.AuthorizationCodeConfig
import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.core.buildOAuth2Provider
import id.walt.openid4vci.repository.authorization.AuthorizationCodeConsumption
import id.walt.openid4vci.repository.authorization.AuthorizationCodeExchange
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.AuthorizationGrantBinding
import id.walt.openid4vci.repository.authorization.AuthorizationGrantState
import id.walt.openid4vci.repository.authorization.InMemoryAuthorizationCodeRepository
import id.walt.openid4vci.repository.refresh.InMemoryRefreshTokenRepository
import id.walt.openid4vci.repository.refresh.RefreshTokenRecord
import id.walt.openid4vci.repository.refresh.RefreshTokenRepository
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.token.AccessTokenRequestResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.deferred.DeferredCredentialRequestResult
import id.walt.openid4vci.tokens.access.AccessTokenAuthorization
import id.walt.openid4vci.tokens.access.AccessTokenAuthorizationScheme
import id.walt.openid4vci.tokens.access.AccessTokenVerifier
import id.walt.openid4vci.tokens.access.ProtectedResourceAccessTokenContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

class AuthorizationGrantLifecycleTest {
    private val client = mapOf("client_id" to listOf("wallet"), "redirect_uri" to listOf("https://wallet.example/cb"))

    private suspend fun OAuth2Provider.authorize(session: Session = DefaultSession(subject = "offer")): String {
        val request = assertIs<AuthorizationRequestResult.Success>(
            createAuthorizationRequest(client + ("response_type" to listOf("code"))),
        ).request
        return assertIs<AuthorizationResponseResult.Success>(createAuthorizationResponse(request, session)).response.code
    }

    private suspend fun OAuth2Provider.exchange(code: String, key: String? = "wallet-key"): AccessTokenResponseResult {
        val form = client + mapOf("grant_type" to listOf("authorization_code"), "code" to listOf(code))
        val request = assertIs<AccessTokenRequestResult.Success>(createAccessTokenRequest(form)).request
        return createAccessTokenResponse(request.withDpopJwkThumbprint(key))
    }

    @Test
    fun malformedVerifierConsumesOnlyPendingCodes() = runTest {
        val config = createTestConfig()
        val provider = buildOAuth2Provider(config)
        fun malformedForm(vararg codes: String) = client + mapOf(
            "grant_type" to listOf("authorization_code"), "code" to codes.toList(), "code_verifier" to listOf("first", "second"),
        )
        suspend fun malformed(code: String) {
            val request = assertIs<AccessTokenRequestResult.Success>(provider.createAccessTokenRequest(malformedForm(code))).request
            val result = assertIs<AccessTokenResponseResult.Failure>(provider.createAccessTokenResponse(request))
            assertEquals("invalid_request", result.error.error)
            assertEquals(400, provider.writeAccessTokenError(result.request, result.error).status)
        }
        val first = provider.authorize()
        val second = provider.authorize()
        val ambiguous = assertIs<AccessTokenRequestResult.Failure>(provider.createAccessTokenRequest(malformedForm(first, second)))
        assertEquals("invalid_request", ambiguous.error.error)
        assertEquals(400, provider.writeAccessTokenError(ambiguous.error).status)
        assertIs<AccessTokenResponseResult.Success>(provider.exchange(first))
        assertIs<AccessTokenResponseResult.Success>(provider.exchange(second))

        val pending = provider.authorize()
        malformed(pending)
        assertIs<AccessTokenResponseResult.Failure>(provider.exchange(pending))
        val claimed = provider.authorize()
        val grants = AuthorizationCodeExchange(config.authorizationCodeRepository, config.authorizationCodeConfig.clock)
        val id = AuthorizationGrant.idFor(claimed)
        assertIs<AuthorizationCodeConsumption.Claimed>(grants.consume(id, AuthorizationGrantBinding("wallet", null, null, null, null)))
        malformed(claimed)
        assertTrue(grants.activate(id, Clock.System.now() + 10.minutes))
        malformed(claimed)
        assertTrue(grants.isActive(id))
    }

    @Test
    fun refreshRejectsMissingAndDifferentGrantAssociationsBeforeMinting() = runTest {
        for (key in listOf(null, "wallet-key")) {
            for (storedId in listOf(null, "other")) {
                val store = InMemoryRefreshTokenRepository()
                val repository = object : RefreshTokenRepository by store {
                    override suspend fun get(tokenSignature: String): RefreshTokenRecord? {
                        val record = store.get(tokenSignature) ?: return null
                        return object : RefreshTokenRecord by record {
                            override val authorizationGrantId = storedId
                        }
                    }
                }
                val provider = buildOAuth2Provider(createTestConfig(refreshTokenRepository = repository))
                val issued = assertIs<AccessTokenResponseResult.Success>(provider.exchange(provider.authorize(), key))
                val request = assertIs<AccessTokenRequestResult.Success>(provider.createAccessTokenRequest(mapOf(
                    "client_id" to listOf("wallet"), "grant_type" to listOf("refresh_token"),
                    "refresh_token" to listOf(assertNotNull(issued.response.refreshToken)),
                ))).request.withDpopJwkThumbprint(key)
                val failure = assertIs<AccessTokenResponseResult.Failure>(provider.createAccessTokenResponse(request))
                assertEquals("invalid_grant", failure.error.error)
                assertEquals(400, provider.writeAccessTokenError(failure.request, failure.error).status)
            }
        }
    }

    @Test
    fun processingDeadlineStartsWhenSigningClaimsTheCode() = runTest {
        for (elapsed in listOf(2.minutes, 5.minutes)) {
            var now = Clock.System.now()
            val clock = object : Clock { override fun now() = now }
            val config = createTestConfig(accessTokenIssuer = object : AccessTokenIssuer {
                override suspend fun issue(claims: Map<String, Any?>): String {
                    now += elapsed
                    return "signed-access-token"
                }
            }).copy(
                authorizationCodeRepository = InMemoryAuthorizationCodeRepository(storeClock = clock),
                authorizationCodeConfig = AuthorizationCodeConfig(clock) { 60 },
            )
            val provider = buildOAuth2Provider(config)
            val code = provider.authorize()
            val result = provider.exchange(code)
            if (elapsed < 5.minutes) assertIs<AccessTokenResponseResult.Success>(result)
            else assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(result).error.error)
        }
    }

    @Test
    fun additionalProofsRevokeOnlyWhenEstablishedBindingsMatch() = runTest {
        val config = createTestConfig()
        val provider = buildOAuth2Provider(config)
        val grants = AuthorizationCodeExchange(config.authorizationCodeRepository, config.authorizationCodeConfig.clock)
        val repeat = AuthorizationGrantBinding("wallet", "https://wallet.example/cb", "digest", "wallet-key", "attestation")
        for (binding in listOf(repeat.copy(dpopThumbprint = null), repeat.copy(attestationThumbprint = null), repeat)) {
            val id = AuthorizationGrant.idFor(provider.authorize())
            assertIs<AuthorizationCodeConsumption.Claimed>(grants.consume(id, binding))
            assertTrue(grants.activate(id, Clock.System.now() + 10.minutes))
            val mismatches = listOf(repeat.copy(clientId = "other"), repeat.copy(redirectUri = null), repeat.copy(verifierDigest = null)) +
                listOfNotNull(binding.dpopThumbprint?.let { repeat.copy(dpopThumbprint = null) },
                    binding.attestationThumbprint?.let { repeat.copy(attestationThumbprint = null) })
            for (mismatch in mismatches) {
                grants.revokeIfBindingsMatch(id, mismatch)
                assertTrue(grants.isActive(id))
            }
            grants.revokeIfBindingsMatch(id, repeat)
            assertFalse(grants.isActive(id))
        }
    }

    @Test
    fun repeatDuringRefreshPersistenceControlsActivation() = runTest {
        for (matching in listOf(false, true)) {
            val saving = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val refresh = object : RefreshTokenRepository by InMemoryRefreshTokenRepository() {
                override suspend fun save(record: RefreshTokenRecord) {
                    saving.complete(Unit)
                    finish.await()
                }
            }
            val config = createTestConfig(refreshTokenRepository = refresh)
            val provider = buildOAuth2Provider(config)
            val code = provider.authorize()
            val winner = async { provider.exchange(code) }
            saving.await()
            val repeat = provider.exchange(code, if (matching) "wallet-key" else "different-key")
            assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(repeat).error.error)
            finish.complete(Unit)
            if (matching) assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(winner.await()).error.error)
            else assertIs<AccessTokenResponseResult.Success>(winner.await())
            val grants = AuthorizationCodeExchange(config.authorizationCodeRepository, config.authorizationCodeConfig.clock)
            assertEquals(!matching, grants.isActive(AuthorizationGrant.idFor(code)))
        }
    }

    @Test
    fun revocationRetriesWhenActivationOrRetentionChangesTheRevision() = runTest {
        for (startActive in listOf(false, true)) {
            val revoking = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val repository = object : InMemoryAuthorizationCodeRepository() {
                override suspend fun updateIfCurrent(id: String, expected: AuthorizationGrant, replacement: AuthorizationGrant): Boolean {
                    if (replacement.state == AuthorizationGrantState.REVOKED) {
                        revoking.complete(Unit)
                        resume.await()
                    }
                    return super.updateIfCurrent(id, expected, replacement)
                }
            }
            val provider = buildOAuth2Provider(createTestConfig().copy(authorizationCodeRepository = repository))
            val grants = AuthorizationCodeExchange(repository, Clock.System)
            val id = AuthorizationGrant.idFor(provider.authorize())
            val binding = AuthorizationGrantBinding("wallet", null, null, null, null)
            val deadline = Clock.System.now() + 10.minutes
            assertIs<AuthorizationCodeConsumption.Claimed>(grants.consume(id, binding))
            if (startActive) assertTrue(grants.activate(id, deadline))
            assertEquals(AuthorizationCodeConsumption.AlreadyUsed, grants.consume(id, binding))
            val replay = async { grants.revokeIfBindingsMatch(id, binding) }
            revoking.await()
            try {
                if (startActive) assertTrue(grants.isActive(id, deadline + 1.minutes))
                else assertTrue(grants.activate(id, deadline))
            } finally {
                resume.complete(Unit)
            }
            replay.await()
            assertFalse(grants.isActive(id))
            assertEquals(AuthorizationCodeConsumption.Invalid, grants.consume(id, binding))
        }
    }

    @Test
    fun failedRefreshPersistenceCannotActivateGrant() = runTest {
        val config = createTestConfig(refreshTokenRepository = object : RefreshTokenRepository by InMemoryRefreshTokenRepository() {
            override suspend fun save(record: RefreshTokenRecord) = error("storage offline")
        })
        val provider = buildOAuth2Provider(config)
        val code = provider.authorize()
        assertEquals("server_error", assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code)).error.error)
        val grants = AuthorizationCodeExchange(config.authorizationCodeRepository, config.authorizationCodeConfig.clock)
        assertFalse(grants.isActive(AuthorizationGrant.idFor(code)))
    }

    @Test
    fun verifiedLegacyTokenSkipsLookupAndTrackedTokensDistinguishStorageOutageFromMissingRecord() = runTest {
        var unavailable = true
        val repository = object : InMemoryAuthorizationCodeRepository() {
            override suspend fun get(id: String): AuthorizationGrant? {
                check(!unavailable)
                return null
            }
        }
        val verifier = object : AccessTokenVerifier {
            override suspend fun verify(token: String, expectedIssuer: String?, expectedAudience: String?) = buildJsonObject {
                if (token == "tracked") put(AuthorizationGrant.TOKEN_CLAIM, "missing")
            }
        }
        val provider = buildOAuth2Provider(createTestConfig(accessTokenVerifier = verifier).copy(authorizationCodeRepository = repository))
        suspend fun poll(token: String) = provider.createDeferredCredentialRequest(
            mapOf("transaction_id" to listOf("transaction")), ProtectedResourceAccessTokenContext(
                AccessTokenAuthorization(AccessTokenAuthorizationScheme.BEARER, token), expectedIssuer = "issuer",
            ),
        )
        assertIs<DeferredCredentialRequestResult.Success>(poll("legacy"))
        val outage = assertIs<DeferredCredentialRequestResult.OAuthFailure>(poll("tracked")).error
        assertEquals("server_error", outage.error)
        assertEquals(500, provider.writeDeferredCredentialError(outage).status)
        unavailable = false
        val missing = assertIs<DeferredCredentialRequestResult.OAuthFailure>(poll("tracked")).error
        assertEquals("invalid_token", missing.error)
        assertEquals(401, provider.writeDeferredCredentialError(missing).status)
    }

    @Test
    fun failedRevocationIsRetryableAndRetentionFollowsMintedTokens() = runTest {
        var fail = true
        val repository = object : InMemoryAuthorizationCodeRepository() {
            override suspend fun updateIfCurrent(id: String, expected: AuthorizationGrant, replacement: AuthorizationGrant): Boolean {
                if (fail && replacement.state == AuthorizationGrantState.REVOKED) error("storage offline")
                return super.updateIfCurrent(id, expected, replacement)
            }
        }
        val grants = AuthorizationCodeExchange(repository, Clock.System)
        val config = createTestConfig().copy(authorizationCodeRepository = repository)
        val provider = buildOAuth2Provider(config)
        val deadline = Clock.System.now() + 2.minutes
        val code = provider.authorize(DefaultSession(subject = "offer", expiresAt = mapOf(
            TokenType.REFRESH_TOKEN to deadline, TokenType.ACCESS_TOKEN to (Clock.System.now() - 1.minutes),
        )))
        val id = AuthorizationGrant.idFor(code)
        val response = assertIs<AccessTokenResponseResult.Success>(provider.exchange(code)).response
        assertEquals(deadline, assertNotNull(repository.get(id)).retainUntil)
        val refresh = assertIs<AccessTokenRequestResult.Success>(provider.createAccessTokenRequest(mapOf(
            "client_id" to listOf("wallet"), "grant_type" to listOf("refresh_token"),
            "refresh_token" to listOf(assertNotNull(response.refreshToken)),
        ))).request.withDpopJwkThumbprint("wallet-key")
        assertIs<AccessTokenResponseResult.Success>(provider.createAccessTokenResponse(refresh))
        assertTrue(assertNotNull(repository.get(id)).retainUntil > deadline)
        assertEquals("server_error", assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code)).error.error)
        assertTrue(grants.isActive(id))
        fail = false
        assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code)).error.error)
        assertFalse(grants.isActive(id))
    }
}
