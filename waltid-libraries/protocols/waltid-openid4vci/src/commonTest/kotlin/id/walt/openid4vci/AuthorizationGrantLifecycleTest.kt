package id.walt.openid4vci

import id.walt.openid4vci.pkce.Pkce
import id.walt.openid4vci.attestation.VerifiedAttestationLifetime
import id.walt.openid4vci.clientauth.attestation.VerifiedClientAttestation
import id.walt.openid4vci.clientauth.AuthenticatedClient
import id.walt.openid4vci.tokens.access.AccessTokenIssuer
import id.walt.openid4vci.core.AuthorizationCodeConfig
import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.core.buildOAuth2Provider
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
import id.walt.openid4vci.responses.token.TokenResponseOptions
import id.walt.openid4vci.responses.token.TokenCredentialAuthorization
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
import kotlin.time.Duration.Companion.seconds

class AuthorizationGrantLifecycleTest {
    private val client = mapOf("client_id" to listOf("wallet"), "redirect_uri" to listOf("https://wallet.example/cb"))

    private suspend fun OAuth2Provider.authorize(
        session: Session = DefaultSession(subject = "offer"),
        parameters: Map<String, List<String>> = emptyMap(),
    ): String {
        val request = assertIs<AuthorizationRequestResult.Success>(
            createAuthorizationRequest(client + ("response_type" to listOf("code")) + parameters),
        ).request
        return assertIs<AuthorizationResponseResult.Success>(createAuthorizationResponse(request, session)).response.code
    }

    private suspend fun OAuth2Provider.exchange(
        code: String,
        key: String? = "wallet-key",
        parameters: Map<String, List<String>> = emptyMap(),
        authenticated: AuthenticatedClient? = null,
    ): AccessTokenResponseResult {
        val form = client + mapOf("grant_type" to listOf("authorization_code"), "code" to listOf(code)) + parameters
        val request = assertIs<AccessTokenRequestResult.Success>(createAccessTokenRequest(form)).request
        return createAccessTokenResponse(request.withDpopJwkThumbprint(key).withAuthenticatedClient(authenticated))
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
        val grants = config.authorizationCodeRepository
        val id = AuthorizationGrant.idFor(claimed)
        val pendingGrant = assertNotNull(grants.get(id))
        val binding = AuthorizationGrantBinding("wallet", null, null, null, null)
        assertTrue(grants.consume(pendingGrant, binding, Clock.System.now() + 5.minutes))
        malformed(claimed)
        assertEquals(AuthorizationGrantState.CLAIMED, grants.get(id)?.state)
        val active = provider.authorize()
        assertIs<AccessTokenResponseResult.Success>(provider.exchange(active))
        malformed(active)
        assertEquals(AuthorizationGrantState.ACTIVE, grants.get(AuthorizationGrant.idFor(active))?.state)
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
    fun queuedClaimCannotCrossAShortenedIssuerDeadline() = runTest {
        val issuedAt = Clock.System.now()
        var now = issuedAt
        val clock = object : Clock { override fun now() = now }
        var lifetime = 300L
        var attemptedClaim = false
        val repository = object : InMemoryAuthorizationCodeRepository(storeClock = clock) {
            override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
                if (grant.state == AuthorizationGrantState.CLAIMED) {
                    attemptedClaim = true
                    now = issuedAt + 60.seconds
                }
                return super.save(grant, expected)
            }
        }
        val provider = buildOAuth2Provider(createTestConfig().copy(authorizationCodeRepository = repository,
            authorizationCodeConfig = AuthorizationCodeConfig(clock) { lifetime }))
        val code = provider.authorize()
        lifetime = 60
        now = issuedAt + 59.seconds
        val result = assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code))
        assertTrue(attemptedClaim)
        assertEquals("invalid_grant", result.error.error)
        val stored = assertNotNull(repository.get(AuthorizationGrant.idFor(code)))
        assertEquals(AuthorizationGrantState.PENDING, stored.state)
        assertEquals(now, stored.retainUntil)
    }

    @Test
    fun activationQueuedAtTheEndOfSigningCannotExtendTheClaim() = runTest {
        val start = Clock.System.now()
        var now = start
        val clock = object : Clock { override fun now() = now }
        var activationAttempted = false
        val repository = object : InMemoryAuthorizationCodeRepository(storeClock = clock) {
            override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
                if (grant.state == AuthorizationGrantState.ACTIVE) {
                    activationAttempted = true
                    now = assertNotNull(expected).retainUntil
                }
                return super.save(grant, expected)
            }
        }
        val provider = buildOAuth2Provider(createTestConfig().copy(authorizationCodeRepository = repository,
            authorizationCodeConfig = AuthorizationCodeConfig(clock)))
        val code = provider.authorize()
        val failure = assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code))
        assertTrue(activationAttempted)
        assertEquals("invalid_grant", failure.error.error)
        assertEquals(AuthorizationGrantState.CLAIMED, repository.get(AuthorizationGrant.idFor(code))?.state)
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
        val verifier = "v".repeat(43)
        val pkce = mapOf("code_challenge" to listOf(Pkce.generateS256CodeChallenge(verifier)), "code_challenge_method" to listOf("S256"))
        val form = mapOf("code_verifier" to listOf(verifier))
        val now = Clock.System.now().epochSeconds
        fun attestedClient(publicKey: String) = AuthenticatedClient(
            id = "wallet",
            authenticationMethod = "attest_jwt_client_auth",
            attestation = VerifiedClientAttestation(
                subject = "wallet",
                confirmationJwk = buildJsonObject {
                    put("kty", "OKP")
                    put("crv", "Ed25519")
                    put("x", publicKey)
                },
                lifetime = VerifiedAttestationLifetime(now - 5, now + 300, clockSkewSeconds = 0),
            ),
        )
        val attested = attestedClient("11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo")
        val otherAttestationKey = attestedClient("PUAXw-hDiVqStwqnTRt-vJyYLM8uxJaMwM1V8Sr0Zgw")
        for (initialKey in listOf(null, "wallet-key")) {
            for (initialClient in listOf(null, attested)) {
                val code = provider.authorize(parameters = pkce)
                val id = AuthorizationGrant.idFor(code)
                assertIs<AccessTokenResponseResult.Success>(provider.exchange(code, initialKey, form, initialClient))
                suspend fun rejected(key: String?, params: Map<String, List<String>>, auth: AuthenticatedClient?) {
                    val response = assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code, key, params, auth))
                    assertEquals("invalid_grant", response.error.error)
                    assertEquals(AuthorizationGrantState.ACTIVE, config.authorizationCodeRepository.get(id)?.state)
                }
                rejected("wallet-key", form + ("client_id" to listOf("other")), attested)
                rejected("wallet-key", form + ("redirect_uri" to listOf("https://wallet.example/other")), attested)
                rejected("wallet-key", mapOf("code_verifier" to listOf("w".repeat(43))), attested)
                if (initialKey != null) rejected("other-key", form, attested)
                if (initialClient != null) {
                    rejected("wallet-key", form, null)
                    rejected("wallet-key", form, otherAttestationKey)
                }
                assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code, "wallet-key", form, attested))
                assertEquals(AuthorizationGrantState.REVOKED, config.authorizationCodeRepository.get(id)?.state)
            }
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
            val claim = assertNotNull(config.authorizationCodeRepository.get(AuthorizationGrant.idFor(code)))
            val replica = buildOAuth2Provider(createTestConfig().copy(
                authorizationCodeRepository = config.authorizationCodeRepository,
                authorizationCodeConfig = AuthorizationCodeConfig(object : Clock { override fun now() = claim.retainUntil }),
            ))
            val repeat = replica.exchange(code, if (matching) "wallet-key" else "different-key")
            assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(repeat).error.error)
            finish.complete(Unit)
            if (matching) assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(winner.await()).error.error)
            else assertIs<AccessTokenResponseResult.Success>(winner.await())
            val grants = config.authorizationCodeRepository
            val expectedState = if (matching) AuthorizationGrantState.REVOKED else AuthorizationGrantState.ACTIVE
            assertEquals(expectedState, grants.get(AuthorizationGrant.idFor(code))?.state)
        }
    }

    @Test
    fun revocationRetriesWhenActivationOrRetentionChangesTheRevision() = runTest {
        for (startActive in listOf(false, true)) {
            val revoking = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val repository = object : InMemoryAuthorizationCodeRepository() {
                override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
                    if (grant.state == AuthorizationGrantState.REVOKED) {
                        revoking.complete(Unit)
                        resume.await()
                    }
                    return super.save(grant, expected)
                }
            }
            val provider = buildOAuth2Provider(createTestConfig().copy(authorizationCodeRepository = repository))
            val code = provider.authorize()
            val id = AuthorizationGrant.idFor(code)
            val deadline = Clock.System.now() + 10.minutes
            if (startActive) {
                assertIs<AccessTokenResponseResult.Success>(provider.exchange(code))
            } else {
                val pending = assertNotNull(repository.get(id))
                val binding = AuthorizationGrantBinding("wallet", client.getValue("redirect_uri").single(), null, "wallet-key", null)
                assertTrue(repository.consume(pending, binding, deadline))
            }
            val replay = async { provider.exchange(code) }
            revoking.await()
            try {
                val current = assertNotNull(repository.get(id))
                val active = current.copy(state = AuthorizationGrantState.ACTIVE, retainUntil = current.retainUntil + 1.minutes,
                    revision = current.revision + 1)
                assertTrue(repository.save(active, current))
            } finally {
                resume.complete(Unit)
            }
            assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(replay.await()).error.error)
            assertEquals(AuthorizationGrantState.REVOKED, repository.get(id)?.state)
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
        val grants = config.authorizationCodeRepository
        assertFalse(grants.get(AuthorizationGrant.idFor(code))?.isActiveAt(Clock.System.now()) == true)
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
    fun matchingReplayAtProviderDeadlineRevokesAcrossReplicas() = runTest {
        verifyReplayAtRetentionBoundary(advanceStore = false)
    }

    @Test
    fun matchingReplayAtStoreDeadlineRevokesForSlowerProvider() = runTest {
        verifyReplayAtRetentionBoundary(advanceStore = true)
    }

    private suspend fun verifyReplayAtRetentionBoundary(advanceStore: Boolean) {
        val start = Clock.System.now()
        var replayTime = start
        var storeTime = start
        val repository = InMemoryAuthorizationCodeRepository(storeClock = object : Clock { override fun now() = storeTime })
        val issuer = object : AccessTokenIssuer {
            override suspend fun issue(claims: Map<String, Any?>) = claims.getValue(AuthorizationGrant.TOKEN_CLAIM) as String
        }
        val verifier = object : AccessTokenVerifier {
            override suspend fun verify(token: String, expectedIssuer: String?, expectedAudience: String?) =
                buildJsonObject { put(AuthorizationGrant.TOKEN_CLAIM, token) }
        }
        val config = createTestConfig(accessTokenIssuer = issuer, accessTokenVerifier = verifier).copy(
            authorizationCodeRepository = repository,
            authorizationCodeConfig = AuthorizationCodeConfig(object : Clock { override fun now() = start }),
        )
        val slow = buildOAuth2Provider(config)
        val replica = buildOAuth2Provider(createTestConfig(accessTokenIssuer = issuer, accessTokenVerifier = verifier).copy(
            authorizationCodeRepository = repository,
            authorizationCodeConfig = AuthorizationCodeConfig(object : Clock { override fun now() = replayTime }),
        ))
        val code = slow.authorize()
        val original = assertIs<AccessTokenResponseResult.Success>(slow.exchange(code, null)).response.accessToken
        val sibling = assertIs<AccessTokenResponseResult.Success>(slow.exchange(slow.authorize(), null)).response.accessToken
        val deadline = assertNotNull(repository.get(AuthorizationGrant.idFor(code))).retainUntil
        if (advanceStore) storeTime = deadline else replayTime = deadline
        suspend fun poll(token: String) = slow.createDeferredCredentialRequest(
            mapOf("transaction_id" to listOf("transaction")), ProtectedResourceAccessTokenContext(
                AccessTokenAuthorization(AccessTokenAuthorizationScheme.BEARER, token), expectedIssuer = "issuer",
            ),
        )
        assertIs<DeferredCredentialRequestResult.Success>(poll(original))
        assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(replica.exchange(code, null)).error.error)
        assertEquals(AuthorizationGrantState.REVOKED, repository.get(AuthorizationGrant.idFor(code))?.state)
        val error = assertIs<DeferredCredentialRequestResult.OAuthFailure>(poll(original)).error
        assertEquals("invalid_token", error.error)
        assertEquals(401, slow.writeDeferredCredentialError(error).status)
        assertIs<DeferredCredentialRequestResult.Success>(poll(sibling))
    }

    @Test
    fun replayBetweenRefreshChecksPreventsMinting() = runTest {
        var minted = 0
        val issuer = object : AccessTokenIssuer {
            override suspend fun issue(claims: Map<String, Any?>): String = "token-${++minted}"
        }
        val config = createTestConfig(accessTokenIssuer = issuer)
        val provider = buildOAuth2Provider(config)
        val code = provider.authorize()
        val original = assertIs<AccessTokenResponseResult.Success>(provider.exchange(code)).response
        val request = assertIs<AccessTokenRequestResult.Success>(provider.createAccessTokenRequest(mapOf(
            "client_id" to listOf("wallet"), "grant_type" to listOf("refresh_token"),
            "refresh_token" to listOf(assertNotNull(original.refreshToken)),
        ))).request.withDpopJwkThumbprint("wallet-key")
        var resolverRan = false
        val options = TokenResponseOptions(credentialAuthorizationResolver = { _, _ ->
            resolverRan = true
            // Refresh passed the first check. Complete a matching replay before the pre-mint check.
            assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code)).error.error)
            TokenCredentialAuthorization(emptyList(), false, Clock.System.now() + 1.minutes)
        })
        val failure = assertIs<AccessTokenResponseResult.Failure>(provider.createAccessTokenResponse(request, options))
        assertEquals(400, provider.writeAccessTokenError(failure.request, failure.error).status)
        assertEquals("invalid_grant", failure.error.error)
        assertTrue(resolverRan, "Refresh must reach the resolver before the replay")
        assertEquals(AuthorizationGrantState.REVOKED, config.authorizationCodeRepository.get(AuthorizationGrant.idFor(code))?.state)
        assertEquals(1, minted)
    }

    @Test
    fun refreshRetriesRetentionOnlyAfterAConcurrentRevisionChange() = runTest {
        for (concurrentUpdate in listOf(false, true)) {
            var attempts = 0
            val repository = object : InMemoryAuthorizationCodeRepository() {
                override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
                    if (expected?.state == AuthorizationGrantState.ACTIVE && grant.state == AuthorizationGrantState.ACTIVE) {
                        attempts++
                        if (attempts == 1) {
                            if (concurrentUpdate) assertTrue(super.save(expected.copy(revision = grant.revision), expected))
                            return false
                        }
                    }
                    return super.save(grant, expected)
                }
            }
            val provider = buildOAuth2Provider(createTestConfig().copy(authorizationCodeRepository = repository))
            val now = Clock.System.now()
            val code = provider.authorize(DefaultSession(subject = "offer", expiresAt = mapOf(
                TokenType.REFRESH_TOKEN to now + 2.minutes, TokenType.ACCESS_TOKEN to now - 1.minutes,
            )))
            val issued = assertIs<AccessTokenResponseResult.Success>(provider.exchange(code)).response
            val request = assertIs<AccessTokenRequestResult.Success>(provider.createAccessTokenRequest(mapOf(
                "client_id" to listOf("wallet"), "grant_type" to listOf("refresh_token"),
                "refresh_token" to listOf(assertNotNull(issued.refreshToken)),
            ))).request.withDpopJwkThumbprint("wallet-key")
            val result = provider.createAccessTokenResponse(request)
            if (concurrentUpdate) {
                assertIs<AccessTokenResponseResult.Success>(result)
                assertEquals(2, attempts)
            } else {
                assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(result).error.error)
                assertEquals(1, attempts)
            }
        }
    }

    @Test
    fun failedRevocationIsRetryableAndRetentionFollowsMintedTokens() = runTest {
        var fail = true
        val repository = object : InMemoryAuthorizationCodeRepository() {
            override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
                if (fail && grant.state == AuthorizationGrantState.REVOKED) error("storage offline")
                return super.save(grant, expected)
            }
        }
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
        assertEquals(AuthorizationGrantState.ACTIVE, repository.get(id)?.state)
        fail = false
        assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code)).error.error)
        assertEquals(AuthorizationGrantState.REVOKED, repository.get(id)?.state)
    }
}
