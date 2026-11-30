package id.walt.verifier2

import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.Verification2Session
import io.ktor.http.Url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * What every [VerificationSessionRepository] must do, so that the Redis store can replace the in-memory one without
 * a change in behaviour. Each store runs the same tests.
 */
abstract class VerificationSessionRepositoryContract {
    protected abstract val repository: VerificationSessionRepository

    protected val sessionIds = mutableListOf<String>()

    protected fun newSession(): Verification2Session =
        verificationSession("contract-${Uuid.random()}").also { sessionIds += it.id }

    @Test
    fun `a created session reads back unchanged`() = runTest {
        val session = newSession()
        repository.create(session)

        assertEquals(session, repository.get(session.id)?.session)
    }

    @Test
    fun `create returns version 0`() = runTest {
        assertEquals(0, repository.create(newSession()).version)
    }

    @Test
    fun `create refuses an id that exists`() = runTest {
        val session = newSession()
        repository.create(session)

        assertFailsWith<DuplicateVerificationSessionException> { repository.create(session) }
    }

    @Test
    fun `get returns null for an unknown id`() = runTest {
        assertNull(repository.get(newSession().id))
    }

    @Test
    fun `compare and set returns the next version`() = runTest {
        val created = repository.create(newSession())

        assertEquals(1, repository.compareAndSet(created.session.id, 0, created.session).version)
    }

    @Test
    fun `compare and set stores the new session`() = runTest {
        val created = repository.create(newSession())
        repository.compareAndSet(created.session.id, 0, created.session.copy(statusReason = "changed"))

        assertEquals("changed", repository.get(created.session.id)?.session?.statusReason)
    }

    @Test
    fun `compare and set refuses a stale version`() = runTest {
        val created = repository.create(newSession())
        repository.compareAndSet(created.session.id, 0, created.session)

        assertFailsWith<StaleVerificationSessionException> {
            repository.compareAndSet(created.session.id, 0, created.session)
        }
    }

    @Test
    fun `compare and set reports an unknown session as not found`() = runTest {
        val session = newSession()

        assertFailsWith<VerificationSessionNotFoundException> { repository.compareAndSet(session.id, 0, session) }
    }

    @Test
    fun `compare and set refuses to change the session id`() = runTest {
        val created = repository.create(newSession())

        assertFailsWith<IllegalStateException> {
            repository.compareAndSet(created.session.id, 0, created.session.copy(id = "another-${Uuid.random()}"))
        }
    }

    @Test
    fun `delete reports an existing session`() = runTest {
        val created = repository.create(newSession())

        assertTrue(repository.delete(created.session.id))
    }

    @Test
    fun `a deleted session reads as absent`() = runTest {
        val created = repository.create(newSession())
        repository.delete(created.session.id)

        assertNull(repository.get(created.session.id))
    }

    @Test
    fun `delete reports an unknown session`() = runTest {
        assertFalse(repository.delete(newSession().id))
    }

    @Test
    fun `a claim marks the session as validating`() = runTest {
        val created = repository.create(newSession())
        repository.claimForProcessing(created.session.id)

        assertEquals(
            Verification2Session.VerificationSessionStatus.VALIDATING_RECEIVED_REQUEST,
            repository.get(created.session.id)?.session?.status,
        )
    }

    @Test
    fun `a second claim is refused`() = runTest {
        val created = repository.create(newSession())
        repository.claimForProcessing(created.session.id)

        assertFailsWith<VerificationSessionAlreadyUsedException> { repository.claimForProcessing(created.session.id) }
    }

    @Test
    fun `a claim on a successful single-use session is refused`() = runTest {
        val created = repository.create(
            newSession().copy(reattemptable = false, status = Verification2Session.VerificationSessionStatus.SUCCESSFUL)
        )

        assertFailsWith<VerificationSessionAlreadyUsedException> { repository.claimForProcessing(created.session.id) }
    }

    @Test
    fun `a claim on a successful reusable session is accepted`() = runTest {
        val created = repository.create(newSession().copy(status = Verification2Session.VerificationSessionStatus.SUCCESSFUL))
        repository.claimForProcessing(created.session.id)

        assertEquals(
            Verification2Session.VerificationSessionStatus.VALIDATING_RECEIVED_REQUEST,
            repository.get(created.session.id)?.session?.status,
        )
    }

    @Test
    fun `a claim on an unknown session reports not found`() = runTest {
        assertFailsWith<VerificationSessionNotFoundException> { repository.claimForProcessing(newSession().id) }
    }

    @Test
    fun `restoring an unchanged claim returns the session to its state before the claim`() = runTest {
        val created = repository.create(newSession())
        repository.restoreProcessingClaim(repository.claimForProcessingWithOriginal(created.session.id))

        assertEquals(Verification2Session.VerificationSessionStatus.ACTIVE, repository.get(created.session.id)?.session?.status)
    }

    @Test
    fun `restoring a claim never overwrites later progress`() = runTest {
        val created = repository.create(newSession())
        val claim = repository.claimForProcessingWithOriginal(created.session.id)
        repository.update(created.session.id) { attempted = true }
        repository.restoreProcessingClaim(claim)

        assertEquals(true, repository.get(created.session.id)?.session?.attempted)
    }

    /**
     * Real threads, so that the updates overlap. update() tries 5 times, and an attempt fails only when another
     * writer commits during it. Each writer commits once, so 5 writers per session can never exhaust the retries.
     */
    @Test
    fun `concurrent updates keep every change`() = runBlocking(Dispatchers.IO) {
        val lengths = List(20) {
            val created = repository.create(newSession())
            List(5) {
                async { repository.update(created.session.id) { statusReason = (statusReason ?: "") + "x" } }
            }.awaitAll()
            repository.get(created.session.id)?.session?.statusReason?.length
        }

        assertEquals(List(20) { 5 }, lengths)
    }

    @Test
    fun `a returned session cannot change the stored one`() = runTest {
        val created = repository.create(newSession())
        created.session.status = Verification2Session.VerificationSessionStatus.FAILED

        assertEquals(Verification2Session.VerificationSessionStatus.ACTIVE, repository.get(created.session.id)?.session?.status)
    }

    @Test
    fun `an unused session past its expiry reads as absent`() = runTest {
        val session = newSession().copy(expirationDate = Clock.System.now() - 1.minutes)
        repository.create(session)

        assertNull(repository.get(session.id))
    }

    @Test
    fun `a used session past its request expiry reads until its retention date`() = runTest {
        val session = newSession().copy(
            expirationDate = Clock.System.now() - 1.minutes,
            retentionDate = Clock.System.now() + 1.minutes,
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL,
            attempted = true,
        )
        repository.create(session)

        assertNotNull(repository.get(session.id))
    }

    @Test
    fun `a used session with no retention date is kept`() = runTest {
        val session = newSession().copy(
            expirationDate = Clock.System.now() - 1.minutes,
            retentionDate = null,
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL,
            attempted = true,
        )
        repository.create(session)

        assertNotNull(repository.get(session.id))
    }

    @Test
    fun `an unused session expires even when retention is indefinite`() = runTest {
        val session = newSession().copy(expirationDate = Clock.System.now() - 1.minutes, retentionDate = null)
        repository.create(session)

        assertNull(repository.get(session.id))
    }
}

class InMemoryVerificationSessionRepositoryContractTest : VerificationSessionRepositoryContract() {
    override val repository: VerificationSessionRepository = InMemoryVerificationSessionRepository()
}

@Tag("redis")
class RedisVerificationSessionRepositoryContractTest : VerificationSessionRepositoryContract() {
    override val repository: VerificationSessionRepository =
        RedisVerificationSessionRepository(RedisTestServer.sharedStorePool, VerificationSessionValueCodec.Identity)

    // A session with no retention date has no TTL, so it would stay in the test Redis.
    @AfterTest
    fun deleteSessions() {
        RedisTestServer.admin().use { admin -> sessionIds.forEach { admin.del(RedisTestServer.key(it)) } }
    }
}

/** The same contract with each value encrypted, under the store's ACL user. */
@Tag("redis")
class EncryptedRedisVerificationSessionRepositoryContractTest : VerificationSessionRepositoryContract() {
    override val repository: VerificationSessionRepository = RedisVerificationSessionRepository(
        RedisTestServer.sharedStorePool,
        AesGcmSessionValueCodec(SessionEncryptionKey.parse("7c".repeat(32))),
    )

    @AfterTest
    fun deleteSessions() {
        RedisTestServer.admin().use { admin -> sessionIds.forEach { admin.del(RedisTestServer.key(it)) } }
    }
}

internal fun verificationSession(id: String) = Verification2Session(
    id = id,
    setup = CrossDeviceFlowSetup(
        core = GeneralFlowConfig(
            dcqlQuery = Json.decodeFromString(
                """{"credentials":[{"id":"stub","format":"dc+sd-jwt","meta":{"vct_values":["https://example.com/stub"]}}]}"""
            ),
        ),
    ),
    authorizationRequest = AuthorizationRequest(clientId = "https://verifier.example.com"),
    authorizationRequestUrl = Url("openid4vp://authorize?client_id=test"),
    requestMode = Verification2Session.RequestMode.URL_ENCODED,
    status = Verification2Session.VerificationSessionStatus.ACTIVE,
)
