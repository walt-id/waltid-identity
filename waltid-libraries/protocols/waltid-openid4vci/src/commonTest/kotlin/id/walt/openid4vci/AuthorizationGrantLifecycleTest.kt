package id.walt.openid4vci

import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.core.buildOAuth2Provider
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.AuthorizationGrantRepository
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

    private suspend fun OAuth2Provider.exchange(code: String, key: String = "wallet-key"): AccessTokenResponseResult {
        val form = client + mapOf("grant_type" to listOf("authorization_code"), "code" to listOf(code))
        val request = assertIs<AccessTokenRequestResult.Success>(createAccessTokenRequest(form)).request
        return createAccessTokenResponse(request.withDpopJwkThumbprint(key))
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
            val grants = config.authorizationCodeRepository as AuthorizationGrantRepository
            assertEquals(!matching, grants.isActive(AuthorizationGrantRepository.grantId(code)))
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
        val grants = config.authorizationCodeRepository as AuthorizationGrantRepository
        assertFalse(grants.isActive(AuthorizationGrantRepository.grantId(code)))
    }

    @Test
    fun verifiedLegacyTokenSkipsLookupAndTrackedTokensDistinguishStorageOutageFromMissingRecord() = runTest {
        var unavailable = true
        val grants = object : InMemoryAuthorizationCodeRepository() {
            override suspend fun read(id: String): AuthorizationGrant? {
                check(!unavailable)
                return null
            }
        }
        val verifier = object : AccessTokenVerifier {
            override suspend fun verify(token: String, expectedIssuer: String?, expectedAudience: String?) = buildJsonObject {
                if (token == "tracked") put(AuthorizationGrantRepository.ACCESS_TOKEN_CLAIM, "missing")
            }
        }
        val provider = buildOAuth2Provider(createTestConfig(accessTokenVerifier = verifier).copy(authorizationCodeRepository = grants))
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
        val grants = object : InMemoryAuthorizationCodeRepository() {
            suspend fun stored(id: String) = read(id)
            override suspend fun replace(id: String, expected: AuthorizationGrant?, replacement: AuthorizationGrant): Boolean {
                if (fail && replacement.state == AuthorizationGrantState.REVOKED) error("storage offline")
                return super.replace(id, expected, replacement)
            }
        }
        val config = createTestConfig().copy(authorizationCodeRepository = grants)
        val provider = buildOAuth2Provider(config)
        val deadline = Clock.System.now() + 2.minutes
        val code = provider.authorize(DefaultSession(subject = "offer", expiresAt = mapOf(
            TokenType.REFRESH_TOKEN to deadline, TokenType.ACCESS_TOKEN to (Clock.System.now() - 1.minutes),
        )))
        val id = AuthorizationGrantRepository.grantId(code)
        val response = assertIs<AccessTokenResponseResult.Success>(provider.exchange(code)).response
        assertEquals(deadline, assertNotNull(grants.stored(id)).retainUntil)
        val refresh = assertIs<AccessTokenRequestResult.Success>(provider.createAccessTokenRequest(mapOf(
            "client_id" to listOf("wallet"), "grant_type" to listOf("refresh_token"),
            "refresh_token" to listOf(assertNotNull(response.refreshToken)),
        ))).request.withDpopJwkThumbprint("wallet-key")
        assertIs<AccessTokenResponseResult.Success>(provider.createAccessTokenResponse(refresh))
        assertTrue(assertNotNull(grants.stored(id)).retainUntil > deadline)
        assertEquals("server_error", assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code)).error.error)
        assertTrue(grants.isActive(id))
        fail = false
        assertEquals("invalid_grant", assertIs<AccessTokenResponseResult.Failure>(provider.exchange(code)).error.error)
        assertFalse(grants.isActive(id))
    }
}
