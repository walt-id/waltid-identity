package id.walt.issuer2.repository.openid4vci

import id.walt.openid4vci.DefaultClient
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.TokenType
import id.walt.openid4vci.repository.authorization.DuplicateCodeException
import id.walt.openid4vci.repository.refresh.DefaultRefreshTokenRecord
import id.walt.openid4vci.requests.token.DefaultAccessTokenRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class ConfiguredRefreshTokenRepositoryTest {

    @Test
    fun saveGetRejectDuplicateAndRotateDeactivatesOldToken() = runTest {
        val repository = ConfiguredRefreshTokenRepository()
        val record = testRefreshRecord("initial")
        val replacement = testRefreshRecord("replacement")

        repository.save(record)

        assertEquals(record, repository.get(record.tokenSignature))
        assertFailsWith<DuplicateCodeException> {
            repository.save(record)
        }

        assertFailsWith<DuplicateCodeException> { repository.rotate(record.tokenSignature, record) }
        assertEquals(record, repository.rotate(record.tokenSignature, replacement))
        assertFalse(repository.get(record.tokenSignature)!!.active)
        assertEquals(replacement, repository.get(replacement.tokenSignature))
        assertNull(repository.rotate(record.tokenSignature, testRefreshRecord("second-replacement")))
    }

    @Test
    fun rotateMarksExpiredTokenInactiveAndDoesNotStoreReplacement() = runTest {
        val repository = ConfiguredRefreshTokenRepository()
        val expired = testRefreshRecord("expired", expiresAt = timestampOffset(-1.minutes))
        val replacement = testRefreshRecord("replacement")

        repository.save(expired)

        assertNull(repository.rotate(expired.tokenSignature, replacement))
        assertFalse(repository.get(expired.tokenSignature)!!.active)
        assertNull(repository.get(replacement.tokenSignature))
    }

    @Test
    fun concurrentRotateReturnsRecordOnce() = runTest {
        val repository = ConfiguredRefreshTokenRepository()
        checkConcurrentRefreshRotation(repository, repository)
    }
}

internal suspend fun checkConcurrentRefreshRotation(
    first: ConfiguredRefreshTokenRepository,
    second: ConfiguredRefreshTokenRepository,
) = coroutineScope {
    val record = testRefreshRecord("concurrent").copy(dpopJwkThumbprint = null)
    val replacements = listOf("first", "second").map { label ->
        record.copy(tokenSignature = "${record.tokenSignature}-$label", dpopJwkThumbprint = "key-$label")
    }
    first.save(record)

    val start = CyclicBarrier(2)
    val results = listOf(first, second).zip(replacements).map { (repository, replacement) ->
        async(Dispatchers.IO) {
            start.await(10, TimeUnit.SECONDS)
            repository.rotate(record.tokenSignature, replacement)
        }
    }.awaitAll()

    assertEquals(listOf(record), results.filterNotNull())
    assertFalse(second.get(record.tokenSignature)!!.active)
    replacements.forEachIndexed { index, replacement ->
        assertEquals(if (results[index] != null) replacement else null, first.get(replacement.tokenSignature))
    }
}

internal fun testRefreshRecord(
    label: String,
    expiresAt: Instant = timestampOffset(5.minutes),
): DefaultRefreshTokenRecord {
    val suffix = "${Clock.System.now().toEpochMilliseconds()}-${Random.nextLong()}-$label"
    val accessTokenExpiresAt = timestampOffset(5.minutes)
    val session = DefaultSession(
        subject = "subject-$suffix",
        expiresAt = mapOf(
            TokenType.ACCESS_TOKEN to accessTokenExpiresAt,
            TokenType.REFRESH_TOKEN to expiresAt,
        ),
        customAttributes = mapOf("issuance_session_id" to "issuance-session-$suffix"),
    )
    val client = DefaultClient(
        id = "wallet-client-$suffix",
        redirectUris = listOf("https://wallet.example/callback"),
        grantTypes = setOf("authorization_code", "refresh_token"),
        responseTypes = setOf("code"),
        scopes = setOf("openid"),
        audience = setOf("issuer2"),
    )
    val accessTokenRequest = DefaultAccessTokenRequest(
        id = "request-$suffix",
        requestedAt = timestampOffset(0.minutes),
        client = client,
        grantTypes = setOf("authorization_code"),
        handledGrantTypes = setOf("authorization_code"),
        requestedScopes = setOf("openid"),
        grantedScopes = setOf("openid"),
        requestedAudience = setOf("issuer2"),
        grantedAudience = setOf("issuer2"),
        requestForm = mapOf(
            "grant_type" to listOf("authorization_code"),
            "client_id" to listOf(client.id),
        ),
        session = session,
        issClaim = "http://localhost",
    )

    return DefaultRefreshTokenRecord(
        dpopJwkThumbprint = "verified-wallet-thumbprint",
        tokenSignature = "refresh-token-signature-$suffix",
        active = true,
        accessTokenRequest = accessTokenRequest,
        accessTokenSignature = "access-token-signature-$suffix",
        clientId = client.id,
        grantedScopes = setOf("openid"),
        grantedAudience = setOf("issuer2"),
        session = session,
        expiresAt = expiresAt,
    )
}

private fun timestampOffset(duration: kotlin.time.Duration): Instant =
    Instant.fromEpochMilliseconds(Clock.System.now().plus(duration).toEpochMilliseconds())
