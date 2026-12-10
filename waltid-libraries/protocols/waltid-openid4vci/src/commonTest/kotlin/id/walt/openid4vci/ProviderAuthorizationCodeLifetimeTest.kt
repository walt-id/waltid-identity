package id.walt.openid4vci

import id.walt.openid4vci.repository.authorization.AuthorizationGrantRepository
import id.walt.openid4vci.repository.authorization.AuthorizationGrantBinding
import id.walt.openid4vci.repository.authorization.InMemoryAuthorizationCodeRepository
import id.walt.openid4vci.core.AuthorizationCodeConfig
import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.core.buildOAuth2Provider
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRecord
import id.walt.openid4vci.repository.authorization.DefaultAuthorizationCodeRecord
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.token.AccessTokenRequestResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.tokens.access.AccessTokenIssuer
import id.walt.openid4vci.tokens.refresh.RefreshTokenGenerationRequest
import id.walt.openid4vci.tokens.refresh.RefreshTokenIssuer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class ProviderAuthorizationCodeLifetimeTest {
    private val start = Instant.parse("2030-01-01T00:00:00Z")
    private var now = start
    private val clock = object : Clock { override fun now() = now }
    // Return even expired records so that only the provider can enforce the deadline.
    private val records = mutableMapOf<String, DefaultAuthorizationCodeRecord>()
    private var accessTokens = 0
    private var refreshTokens = 0

    private fun provider(policy: AuthorizationCodeConfig) = buildOAuth2Provider(
        createTestConfig(
            accessTokenIssuer = object : AccessTokenIssuer {
                override suspend fun issue(claims: Map<String, Any?>): String {
                    accessTokens++
                    return "access-$accessTokens"
                }
            },
            refreshTokenIssuer = object : RefreshTokenIssuer {
                override suspend fun issue(request: RefreshTokenGenerationRequest): String {
                    refreshTokens++
                    return "refresh-$refreshTokens"
                }
                override fun signature(token: String): String = token
            },
        ).copy(
            authorizationCodeConfig = policy,
            authorizationCodeRepository = object : InMemoryAuthorizationCodeRepository(storeClock = clock) {
                override suspend fun save(record: AuthorizationCodeRecord) {
                    records[record.code] = assertIs<DefaultAuthorizationCodeRecord>(record)
                }
                override suspend fun redeem(
                    id: String,
                    binding: AuthorizationGrantBinding?,
                    isWithinLifetime: suspend (AuthorizationCodeRecord) -> Boolean,
                ): AuthorizationCodeRecord? {
                    val code = records.keys.firstOrNull { AuthorizationGrantRepository.grantId(it) == id }
                    if (code != null) records.remove(code)?.let { super.save(it) }
                    return super.redeem(id, binding, isWithinLifetime)
                }
            },
        ),
    )

    private val client = mapOf("client_id" to listOf("wallet"), "redirect_uri" to listOf("https://wallet.example/cb"))

    private suspend fun OAuth2Provider.authorize(): String {
        val request = assertIs<AuthorizationRequestResult.Success>(
            createAuthorizationRequest(client + ("response_type" to listOf("code"))),
        ).request
        return assertIs<AuthorizationResponseResult.Success>(
            createAuthorizationResponse(request, DefaultSession(subject = "subject")),
        ).response.code
    }

    private suspend fun OAuth2Provider.redeem(code: String): AccessTokenResponseResult {
        val request = assertIs<AccessTokenRequestResult.Success>(
            createAccessTokenRequest(client + mapOf("grant_type" to listOf("authorization_code"), "code" to listOf(code))),
        ).request
        return createAccessTokenResponse(request)
    }

    private suspend fun OAuth2Provider.assertInvalidGrant(code: String) {
        val issuedBefore = accessTokens to refreshTokens
        val failure = assertIs<AccessTokenResponseResult.Failure>(redeem(code))
        assertEquals(OAuthErrorCodes.INVALID_GRANT, failure.error.error)
        assertEquals(400, writeAccessTokenError(failure.request, failure.error).status)
        assertEquals(issuedBefore, accessTokens to refreshTokens)
        assertNull(records[code])
    }

    @Test
    fun defaultDeadlineAppliesEvenWhenRepositoryReturnsExpiredCodes() = runTest {
        val provider = provider(AuthorizationCodeConfig(clock))
        val before = provider.authorize()
        val at = provider.authorize()
        val after = provider.authorize()
        assertEquals(start, records.getValue(before).issuedAt)
        assertEquals(start + 300.seconds, records.getValue(before).expiresAt)

        now = start + 299_999.milliseconds
        assertIs<AccessTokenResponseResult.Success>(provider.redeem(before))
        now = start + 300.seconds
        provider.assertInvalidGrant(at)
        now = start + 302.seconds
        provider.assertInvalidGrant(after)
        assertNotNull(assertIs<AccessTokenResponseResult.Success>(provider.redeem(provider.authorize())).response.refreshToken)
        assertEquals(2 to 2, accessTokens to refreshTokens)
    }

    @Test
    fun configuredHaipLifetimeExpiresAtSixtySeconds() = runTest {
        val provider = provider(AuthorizationCodeConfig(clock) { 60 })
        val before = provider.authorize()
        val at = provider.authorize()
        now = start + 59_999.milliseconds
        assertIs<AccessTokenResponseResult.Success>(provider.redeem(before))
        now = start + 60.seconds
        provider.assertInvalidGrant(at)
    }

    @Test
    fun configuredTenMinuteLifetimeExpiresAtItsDeadline() = runTest {
        val provider = provider(AuthorizationCodeConfig(clock) { 600 })
        val before = provider.authorize()
        val at = provider.authorize()
        now = start + 599_999.milliseconds
        assertIs<AccessTokenResponseResult.Success>(provider.redeem(before))
        now = start + 600.seconds
        provider.assertInvalidGrant(at)
    }

    @Test
    fun outstandingCodeUsesEarlierOfOriginalExpiryAndCurrentPolicy() = runTest {
        var seconds = 60L
        val provider = provider(AuthorizationCodeConfig(clock) { seconds })
        val originallyLong = provider.authorize()
        seconds = 10
        val originallyShort = provider.authorize()
        assertEquals(start + 10.seconds, records.getValue(originallyShort).expiresAt)
        now = start + 10.seconds
        provider.assertInvalidGrant(originallyLong)
        seconds = 60
        provider.assertInvalidGrant(originallyShort)
    }

    @Test
    fun defaultPolicyRequiresVerifiableIssuanceTime() = runTest {
        val provider = provider(AuthorizationCodeConfig(clock))
        val legacy = provider.authorize()
        records[legacy] = records.getValue(legacy).copy(issuedAt = null)
        provider.assertInvalidGrant(legacy)
    }

    @Test
    fun redemptionOnALaggingReplicaConsumesTheCode() = runTest {
        val issuer = provider(AuthorizationCodeConfig(clock))
        val behind = object : Clock { override fun now() = start - 1.seconds }
        val replica = provider(AuthorizationCodeConfig(behind))
        val code = issuer.authorize()
        replica.assertInvalidGrant(code)
        issuer.assertInvalidGrant(code)
    }
}
