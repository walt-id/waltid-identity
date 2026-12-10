package id.walt.commons.testing

import id.walt.openid4vci.repository.authorization.AuthorizationGrantBinding
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRepository
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.AuthorizationGrantState
import id.walt.openid4vci.repository.authorization.DefaultAuthorizationCodeRecord
import id.walt.openid4vci.repository.authorization.DuplicateCodeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** Exercise two adapters sharing the same issuer namespace. */
suspend fun checkAuthorizationGrantStorage(first: AuthorizationCodeRepository, second: AuthorizationCodeRepository) {
    val now = Clock.System.now()
    val record = DefaultAuthorizationCodeRecord(
        Uuid.random().toString(), "wallet", null, emptySet(), emptySet(), DefaultSession(subject = "same-offer"),
        now + 5.minutes, issuedAt = now,
    )
    val id = AuthorizationGrant.idFor(record.code)
    val sibling = record.copy(code = Uuid.random().toString())
    first.save(AuthorizationGrant(record))
    first.save(AuthorizationGrant(sibling))
    assertFailsWith<DuplicateCodeException> { second.save(AuthorizationGrant(record)) }

    val pending = assertNotNull(first.get(id))
    assertTrue(pending.codeActive)
    val binding = AuthorizationGrantBinding(record.clientId, null, null, null, null)
    val results = coroutineScope {
        val start = CompletableDeferred<Unit>()
        val claims = listOf(first, second).map { store ->
            async(Dispatchers.Default) {
                start.await()
                store.consume(pending, binding, now + 5.minutes)
            }
        }
        start.complete(Unit)
        claims.awaitAll()
    }
    assertEquals(1, results.count { it })

    val current = assertNotNull(second.get(id))
    assertEquals(AuthorizationGrantState.CLAIMED, current.state)
    assertFalse(current.codeActive)
    assertEquals(id, current.record.code)
    assertEquals(binding, current.binding)
    assertFalse(second.consume(current, binding, current.retainUntil))
    assertFailsWith<IllegalArgumentException> { second.save(pending.copy(revision = current.revision + 1), current) }
    assertFailsWith<IllegalArgumentException> { second.save(current.copy(state = AuthorizationGrantState.REVOKED), current) }
    val revoked = current.copy(revision = 2, state = AuthorizationGrantState.REVOKED)
    assertTrue(second.save(revoked, current))
    assertFalse(first.save(current.copy(revision = 2, state = AuthorizationGrantState.ACTIVE), current))
    val retained = assertNotNull(first.get(id))
    assertEquals(AuthorizationGrantState.REVOKED, retained.state)
    val reactivated = retained.copy(state = AuthorizationGrantState.ACTIVE, revision = retained.revision + 1)
    assertFailsWith<IllegalArgumentException> { first.save(reactivated, retained) }
    assertEquals(retained, second.get(id))
    assertFalse(retained.codeActive)
    assertEquals(AuthorizationGrantState.PENDING, second.get(AuthorizationGrant.idFor(sibling.code))?.state)
    assertNull(first.get(Uuid.random().toString()))
}
