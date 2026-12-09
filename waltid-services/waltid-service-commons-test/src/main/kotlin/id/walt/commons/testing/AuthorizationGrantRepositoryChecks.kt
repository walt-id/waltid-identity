package id.walt.commons.testing

import id.walt.openid4vci.DefaultSession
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    val winners = coroutineScope {
        val start = CompletableDeferred<Unit>()
        val claims = listOf(first, second).map { store ->
            async(Dispatchers.Default) { start.await(); store.redeem(racing, binding) }
        }
        start.complete(Unit)
        claims.awaitAll().count { it != null }
    }
    assertEquals(1, winners)
    assertFalse(first.activate(racing, now + 10.minutes))

    val grant = pending()
    val sibling = pending()
    assertNotNull(first.redeem(grant, binding))
    // The second replica wins between the first one's claim and activation.
    assertNull(second.redeem(grant, binding))
    assertFalse(first.activate(grant, now + 10.minutes))
    assertFalse(second.isActive(grant, now + 20.minutes))

    assertNotNull(second.redeem(sibling, binding))
    for (mismatch in listOf(binding.copy(clientId = "other"), binding.copy(redirectUri = null),
        binding.copy(verifierDigest = null), binding.copy(dpopThumbprint = null), binding.copy(attestationThumbprint = null))) {
        assertNull(first.redeem(sibling, mismatch))
    }
    assertTrue(second.activate(sibling, now + 10.minutes))
    assertTrue(first.isActive(sibling, now + 20.minutes))
    assertTrue(second.isActive(sibling))
    assertNull(first.redeem(sibling, binding))
    assertFalse(second.isActive(sibling))
    assertFalse(first.isActive(Uuid.random().toString()))
}
