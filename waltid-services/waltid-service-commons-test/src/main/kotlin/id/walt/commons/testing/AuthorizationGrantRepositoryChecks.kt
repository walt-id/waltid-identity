package id.walt.commons.testing

import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.repository.authorization.AuthorizationCodeConsumption
import id.walt.openid4vci.repository.authorization.AuthorizationGrantBinding
import id.walt.openid4vci.repository.authorization.AuthorizationGrantRepository
import id.walt.openid4vci.repository.authorization.DefaultAuthorizationCodeRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import id.walt.openid4vci.repository.authorization.DuplicateCodeException
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** Two independent repository instances use the same issuer namespace. */
suspend fun checkAuthorizationGrantStorage(first: AuthorizationGrantRepository, second: AuthorizationGrantRepository) {
    val now = Clock.System.now()
    val binding = AuthorizationGrantBinding("wallet", "https://wallet.example/cb", "digest", "dpop", "attestation")
    suspend fun pending(): String {
        val code = Uuid.random().toString()
        val record = DefaultAuthorizationCodeRecord(
            code, binding.clientId, binding.redirectUri, emptySet(), emptySet(), DefaultSession(subject = "same-offer"),
            now + 5.minutes, issuedAt = now,
        )
        first.save(record)
        assertFailsWith<DuplicateCodeException> { second.save(record) }
        return AuthorizationGrantRepository.grantId(code)
    }
    val racing = pending()
    val results = coroutineScope {
        val start = CompletableDeferred<Unit>()
        val claims = listOf(first, second).map { store ->
            async(Dispatchers.Default) { start.await(); store.consume(racing, binding) }
        }
        start.complete(Unit)
        claims.awaitAll()
    }
    assertEquals(1, results.count { it is AuthorizationCodeConsumption.Claimed })
    assertEquals(1, results.count { it == AuthorizationCodeConsumption.AlreadyUsed })
    assertTrue(first.activate(racing, now + 10.minutes))

    val grant = pending()
    val sibling = pending()
    assertIs<AuthorizationCodeConsumption.Claimed>(first.consume(grant, binding))
    // The second replica wins between the first one's claim and activation.
    assertEquals(AuthorizationCodeConsumption.AlreadyUsed, second.consume(grant, binding))
    second.revokeIfBindingsMatch(grant, binding)
    assertFalse(first.activate(grant, now + 10.minutes))
    assertFalse(second.isActive(grant, now + 20.minutes))

    assertIs<AuthorizationCodeConsumption.Claimed>(second.consume(sibling, binding))
    for (mismatch in listOf(binding.copy(clientId = "other"), binding.copy(redirectUri = null),
        binding.copy(verifierDigest = null), binding.copy(dpopThumbprint = null), binding.copy(attestationThumbprint = null))) {
        assertEquals(AuthorizationCodeConsumption.AlreadyUsed, first.consume(sibling, mismatch))
        first.revokeIfBindingsMatch(sibling, mismatch)
    }
    assertTrue(second.activate(sibling, now + 10.minutes))
    assertTrue(first.isActive(sibling, now + 20.minutes))
    assertTrue(second.isActive(sibling))
    assertEquals(AuthorizationCodeConsumption.AlreadyUsed, first.consume(sibling, binding))
    first.revokeIfBindingsMatch(sibling, binding)
    assertFalse(second.isActive(sibling))
    assertFalse(first.isActive(Uuid.random().toString()))
}
