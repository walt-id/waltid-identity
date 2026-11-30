package id.walt.verifier2

import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import redis.clients.jedis.exceptions.JedisDataException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * What only the Redis store has to prove: the key layout, the TTL, the codec seam, atomic writes across replicas,
 * and the ACL it runs under. [VerificationSessionRepositoryContract] covers the behaviour it shares with the
 * in-memory store.
 */
@Tag("redis")
class RedisVerificationSessionRepositoryTest {
    private val pool = RedisTestServer.sharedStorePool
    private val repository = RedisVerificationSessionRepository(pool, VerificationSessionValueCodec.Identity)
    private val sessionIds = mutableListOf<String>()

    private fun newSession(): Verification2Session =
        verificationSession("redis-${Uuid.random()}").also { sessionIds += it.id }

    /** A session as the service creates one, with the verifier's configured retention. */
    private suspend fun createdSession(retention: Duration?): Verification2Session =
        VerificationSessionCreator.createVerificationSession(
            setup = CrossDeviceFlowSetup(core = GeneralFlowConfig()),
            clientId = "redirect_uri:https://verifier.example.com/response",
            urlPrefix = "https://verifier.example.com",
            urlHost = "openid4vp://authorize",
            retention = retention,
        ).also { sessionIds += it.id }

    private fun pttl(sessionId: String): Long = RedisTestServer.admin().use { it.pttl(RedisTestServer.key(sessionId)) }

    private fun stored(sessionId: String, field: String): String? =
        RedisTestServer.admin().use { it.hget(RedisTestServer.key(sessionId), field) }

    private fun exists(sessionId: String): Boolean = RedisTestServer.admin().use { it.exists(RedisTestServer.key(sessionId)) }

    @AfterTest
    fun deleteSessions() {
        RedisTestServer.admin().use { admin -> sessionIds.forEach { admin.del(RedisTestServer.key(it)) } }
    }

    // --- Layout ---

    @Test
    fun `a session is stored under the verifier2_sessions prefix and its id`() = runTest {
        val session = newSession()
        repository.create(session)

        assertTrue(exists(session.id))
    }

    @Test
    fun `the default codec stores the session as JSON`() = runTest {
        val session = newSession()
        repository.create(session)

        assertEquals(session.id, Json.parseToJsonElement(stored(session.id, "session")!!).jsonObject["id"]?.jsonPrimitive?.content)
    }

    // --- Codec seam ---

    private object PrefixCodec : VerificationSessionValueCodec {
        val prefix = "encoded:".encodeToByteArray()
        override fun encode(sessionId: String, version: Long, value: ByteArray) = prefix + value
        override fun decode(sessionId: String, version: Long, stored: ByteArray) = stored.copyOfRange(prefix.size, stored.size)
    }

    @Test
    fun `each value is written through the codec`() = runTest {
        val session = newSession()
        RedisVerificationSessionRepository(pool, PrefixCodec).create(session)

        assertTrue(stored(session.id, "session")!!.startsWith("encoded:"))
    }

    @Test
    fun `each value is read through the codec`() = runTest {
        val encoding = RedisVerificationSessionRepository(pool, PrefixCodec)
        val session = newSession()
        encoding.create(session)

        assertEquals(session, encoding.get(session.id)?.session)
    }

    @Test
    fun `the version stays outside the encoded value`() = runTest {
        val session = newSession()
        RedisVerificationSessionRepository(pool, PrefixCodec).create(session)

        assertEquals("0", stored(session.id, "version"))
    }

    @Test
    fun `the codec receives the session id and version of each value`() = runTest {
        val encoded = mutableListOf<Pair<String, Long>>()
        val recording = object : VerificationSessionValueCodec {
            override fun encode(sessionId: String, version: Long, value: ByteArray) = value.also { encoded += sessionId to version }
            override fun decode(sessionId: String, version: Long, stored: ByteArray) = stored
        }
        val repository = RedisVerificationSessionRepository(pool, recording)
        val session = newSession()
        repository.create(session)
        repository.compareAndSet(session.id, 0, session)

        assertEquals(listOf(session.id to 0L, session.id to 1L), encoded)
    }

    // --- TTL ---

    @Test
    fun `a new session expires from Redis 10 minutes after it is created`() = runTest {
        val session = createdSession(retention = 24.hours)
        repository.create(session)

        assertTrue(pttl(session.id) in (10.minutes - 30.seconds).inWholeMilliseconds..10.minutes.inWholeMilliseconds)
    }

    @Test
    fun `a used session expires from Redis at the configured retention of 24 hours`() = runTest {
        val session = createdSession(retention = 24.hours)
        repository.create(session)
        repository.update(session.id) {
            attempted = true
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL
        }

        assertTrue(pttl(session.id) in (24.hours - 30.seconds).inWholeMilliseconds..24.hours.inWholeMilliseconds)
    }

    @Test
    fun `a used session with indefinite retention has no Redis expiry`() = runTest {
        val session = createdSession(retention = Duration.INFINITE)
        repository.create(session)
        repository.update(session.id) { attempted = true }

        assertEquals(-1, pttl(session.id))
    }

    // --- Atomic writes. Redis refuses the no-TTL user's PEXPIRE and PERSIST when MULTI queues them, so EXEC
    // aborts and applies nothing. These tests prove that a refused TTL command aborts the whole transaction. ---

    @Test
    fun `a create whose TTL write fails reports the store unavailable`() = runTest {
        RedisTestServer.noTtlPool().use { noTtl ->
            assertFailsWith<VerificationSessionRepositoryUnavailableException> {
                RedisVerificationSessionRepository(noTtl, VerificationSessionValueCodec.Identity).create(newSession())
            }
        }
    }

    @Test
    fun `a create whose TTL write fails leaves no session behind`() = runTest {
        val session = newSession()
        RedisTestServer.noTtlPool().use { noTtl ->
            runCatching { RedisVerificationSessionRepository(noTtl, VerificationSessionValueCodec.Identity).create(session) }
        }

        assertFalse(exists(session.id))
    }

    @Test
    fun `an update whose TTL write fails leaves the stored session unchanged`() = runTest {
        val session = newSession()
        repository.create(session)
        RedisTestServer.noTtlPool().use { noTtl ->
            runCatching { RedisVerificationSessionRepository(noTtl, VerificationSessionValueCodec.Identity).compareAndSet(session.id, 0, session.copy(statusReason = "lost")) }
        }

        assertEquals("0", stored(session.id, "version"))
    }

    // --- WATCH. beforeCommit lands another replica's write between the version check and MULTI. ---

    private fun replicaWritingFirst(write: suspend (String) -> Unit) =
        RedisVerificationSessionRepository(pool, VerificationSessionValueCodec.Identity) { runBlocking { write(it) } }

    @Test
    fun `an update loses to a write that lands after its version check`() = runTest {
        val session = newSession()
        repository.create(session)
        val replica = replicaWritingFirst { repository.update(it) { statusReason = "other replica" } }

        assertFailsWith<StaleVerificationSessionException> {
            replica.compareAndSet(session.id, 0, session.copy(statusReason = "this replica"))
        }
    }

    @Test
    fun `the write that lands after the version check survives`() = runTest {
        val session = newSession()
        repository.create(session)
        val replica = replicaWritingFirst { repository.update(it) { statusReason = "other replica" } }
        runCatching { replica.compareAndSet(session.id, 0, session.copy(statusReason = "this replica")) }

        assertEquals("other replica", repository.get(session.id)?.session?.statusReason)
    }

    @Test
    fun `a create loses to a create of the same id that lands after its existence check`() = runTest {
        val session = newSession()
        val replica = replicaWritingFirst { repository.create(session) }

        assertFailsWith<DuplicateVerificationSessionException> { replica.create(session.copy(statusReason = "this replica")) }
    }

    @Test
    fun `concurrent claims from two replicas let exactly one win per session`() = runBlocking {
        val winners = RedisTestServer.storePool().use { first ->
            RedisTestServer.storePool().use { second ->
                val replicas = listOf(RedisVerificationSessionRepository(first, VerificationSessionValueCodec.Identity), RedisVerificationSessionRepository(second, VerificationSessionValueCodec.Identity))
                List(20) {
                    val session = newSession()
                    replicas[0].create(session)
                    List(8) { claim ->
                        async(Dispatchers.IO) { claimWins(replicas[claim % 2], session.id) }
                    }.awaitAll().count { it }
                }
            }
        }

        assertEquals(List(20) { 1 }, winners)
    }

    private suspend fun claimWins(replica: VerificationSessionRepository, sessionId: String): Boolean = try {
        replica.claimForProcessing(sessionId)
        true
    } catch (_: StaleVerificationSessionException) {
        false
    } catch (_: VerificationSessionAlreadyUsedException) {
        false
    }

    // --- Corruption ---

    @Test
    fun `a session without its value reads as corrupted`() = runTest {
        val session = newSession()
        RedisTestServer.admin().use { it.hset(RedisTestServer.key(session.id), "version", "0") }

        assertFailsWith<VerificationSessionCorruptedException> { repository.get(session.id) }
    }

    // --- Mixed image versions ---

    @Test
    fun `a session with a field that a newer image added reads back`() = runTest {
        val session = newSession()
        repository.create(session)
        RedisTestServer.admin().use { admin ->
            val key = RedisTestServer.key(session.id)
            val stored = Json.parseToJsonElement(admin.hget(key, "session")).jsonObject
            admin.hset(key, "session", JsonObject(stored + ("fieldFromANewerImage" to JsonPrimitive(true))).toString())
        }

        assertEquals(session.id, repository.get(session.id)?.session?.id)
    }

    // --- The ACL. These prove that the suite above ran under it. ---

    @Test
    fun `the store's Redis user cannot run a script`() {
        assertFailsWith<JedisDataException> { pool.eval("return 1") }
    }

    @Test
    fun `the store's Redis user cannot write outside verifier2_`() {
        assertFailsWith<JedisDataException> { pool.set("verifier1_sessions:${Uuid.random()}", "x") }
    }
}
