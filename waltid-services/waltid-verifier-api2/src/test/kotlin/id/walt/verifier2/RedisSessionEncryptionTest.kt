package id.walt.verifier2

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.statics.RunConfiguration
import id.walt.commons.featureflag.FeatureManager
import id.walt.verifier2.data.Verification2Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import redis.clients.jedis.exceptions.JedisDataException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteIfExists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.uuid.Uuid

/**
 * The Redis store with the AES-256-GCM codec: what Redis holds, what does not read back, a key rotation, and reads
 * that race writes. It runs as the store's ACL user, as [RedisVerificationSessionRepositoryTest] does.
 * [EncryptedRedisVerificationSessionRepositoryContractTest] runs the shared contract with the same codec.
 */
@Tag("redis")
class RedisSessionEncryptionTest {
    private val pool = RedisTestServer.sharedStorePool
    private val oldKey = SessionEncryptionKey.parse("5a".repeat(32))
    private val newKey = SessionEncryptionKey.parse("6b".repeat(32))
    private val repository = RedisVerificationSessionRepository(pool, AesGcmSessionValueCodec(oldKey))
    private val rotated = RedisVerificationSessionRepository(pool, AesGcmSessionValueCodec(newKey, listOf(oldKey)))
    private val newKeyOnly = RedisVerificationSessionRepository(pool, AesGcmSessionValueCodec(newKey))
    private val sessionIds = mutableListOf<String>()

    private val claim = "given_name=Erika-${Uuid.random()}"

    private fun newSession(): Verification2Session =
        verificationSession("encrypted-${Uuid.random()}").copy(statusReason = claim).also { sessionIds += it.id }

    private fun newId(): String = "encrypted-${Uuid.random()}".also { sessionIds += it }

    /** The raw `session` field. ISO-8859-1 maps each byte to one character, so a substring search sees every byte. */
    private fun storedValue(sessionId: String): String =
        RedisTestServer.admin().use { it.hget(RedisTestServer.key(sessionId).encodeToByteArray(), "session".encodeToByteArray()) }
            .toString(Charsets.ISO_8859_1)

    private fun storedFields(sessionId: String): Map<ByteArray, ByteArray> =
        RedisTestServer.admin().use { it.hgetAll(RedisTestServer.key(sessionId).encodeToByteArray()) }

    private fun storeFields(sessionId: String, fields: Map<ByteArray, ByteArray>) {
        RedisTestServer.admin().use { it.hset(RedisTestServer.key(sessionId).encodeToByteArray(), fields) }
    }

    @AfterTest
    fun deleteSessions() {
        RedisTestServer.admin().use { admin -> sessionIds.forEach { admin.del(RedisTestServer.key(it)) } }
    }

    // --- What Redis holds ---

    @Test
    fun `the stored value does not hold the session id`() = runTest {
        val session = newSession()
        repository.create(session)

        assertFalse(session.id in storedValue(session.id))
    }

    @Test
    fun `the stored value does not hold a claim value`() = runTest {
        val session = newSession()
        repository.create(session)

        assertFalse(claim in storedValue(session.id))
    }

    @Test
    fun `the version field stays plaintext`() = runTest {
        val session = newSession()
        repository.create(session)
        repository.update(session.id) { attempted = true }

        assertEquals("1", RedisTestServer.admin().use { it.hget(RedisTestServer.key(session.id), "version") })
    }

    @Test
    fun `the Redis store that the persistence settings select writes through the given codec`() = runTest {
        val codec = AesGcmSessionValueCodec(oldKey)
        val session = newSession()
        sessionRepositoryFor(RedisTestServer.storePersistence(), null, codec).create(session)
        val stored = storedFields(session.id).entries.single { it.key.decodeToString() == "session" }.value

        assertEquals(session.id, Json.parseToJsonElement(codec.decode(session.id, 0, stored).decodeToString()).jsonObject["id"]?.jsonPrimitive?.content)
    }

    /** Turns `session-encryption` on from a real HOCON file, as a start would, for [block] only. */
    private suspend fun <T> withSessionEncryption(conf: String, block: suspend () -> T): T {
        val file = Files.createTempFile("session-encryption", ".conf")
        try {
            Files.writeString(file, conf)
            System.setProperty("config.file.session-encryption", file.toString())
            ConfigManager.preclear()
            FeatureManager.preclear()
            RunConfiguration.configArgs = emptyArray()
            FeatureManager.enableFeature(OSSVerifier2FeatureCatalog.sessionEncryptionFeature).getOrThrow()
            return block()
        } finally {
            System.clearProperty("config.file.session-encryption")
            ConfigManager.preclear()
            FeatureManager.preclear()
            file.deleteIfExists()
        }
    }

    @Test
    fun `the store that the service builds encrypts when session-encryption is on`() = runTest {
        val session = newSession()
        withSessionEncryption("encryptionKey = \"${"5a".repeat(32)}\"") {
            Verifier2Service.configuredSessionRepository(RedisTestServer.storePersistence()).create(session)
        }
        val stored = storedFields(session.id).entries.single { it.key.decodeToString() == "session" }.value

        assertEquals(session.id, Json.parseToJsonElement(AesGcmSessionValueCodec(oldKey).decode(session.id, 0, stored).decodeToString()).jsonObject["id"]?.jsonPrimitive?.content)
    }

    // --- What does not read back ---

    @Test
    fun `a value with one changed byte reads as corrupted`() = runTest {
        val session = newSession()
        repository.create(session)
        val tampered = storedFields(session.id).mapValues { (field, value) ->
            if (field.decodeToString() == "session") value.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() } else value
        }
        storeFields(session.id, tampered)

        assertFailsWith<VerificationSessionCorruptedException> { repository.get(session.id) }
    }

    @Test
    fun `a value copied to another session id reads as corrupted`() = runTest {
        val session = newSession()
        repository.create(session)
        val otherId = newId()
        storeFields(otherId, storedFields(session.id))

        assertFailsWith<VerificationSessionCorruptedException> { repository.get(otherId) }
    }

    @Test
    fun `a value paired with another version reads as corrupted`() = runTest {
        val session = newSession()
        repository.create(session)
        RedisTestServer.admin().use { it.hset(RedisTestServer.key(session.id), "version", "1") }

        assertFailsWith<VerificationSessionCorruptedException> { repository.get(session.id) }
    }

    @Test
    fun `a plaintext value reads as corrupted`() = runTest {
        val session = newSession()
        RedisVerificationSessionRepository(pool, VerificationSessionValueCodec.Identity).create(session)

        assertFailsWith<VerificationSessionCorruptedException> { repository.get(session.id) }
    }

    @Test
    fun `a claim on a value that does not decode reports a corrupted session`() = runTest {
        val session = newSession()
        RedisVerificationSessionRepository(pool, VerificationSessionValueCodec.Identity).create(session)

        assertFailsWith<VerificationSessionCorruptedException> { repository.claimForProcessing(session.id) }
    }

    // --- Key rotation ---

    @Test
    fun `a session under the old key reads once that key is a fallback`() = runTest {
        val session = newSession()
        repository.create(session)

        assertEquals(session, rotated.get(session.id)?.session)
    }

    @Test
    fun `a write after the rotation encrypts under the new key`() = runTest {
        val session = newSession()
        repository.create(session)
        rotated.update(session.id) { statusReason = "after the rotation" }

        assertEquals("after the rotation", newKeyOnly.get(session.id)?.session?.statusReason)
    }

    @Test
    fun `a session under a dropped key reads as corrupted`() = runTest {
        val session = newSession()
        repository.create(session)

        assertFailsWith<VerificationSessionCorruptedException> { newKeyOnly.get(session.id) }
    }

    // --- Concurrency. Real threads, so that the calls overlap. ---

    /**
     * The AAD holds the version, so a read that took the version and the value from two different writes could not
     * decrypt. The store reads both in one HMGET. One writer commits 300 times while 4 readers read.
     */
    @Test
    fun `reads during writes never pair a version with another version's value`() = runBlocking(Dispatchers.IO) {
        val session = newSession()
        repository.create(session)
        val writing = AtomicBoolean(true)
        val reads = AtomicInteger()
        val corrupted = AtomicInteger()
        val readers = List(4) {
            async {
                while (writing.get()) {
                    try {
                        repository.get(session.id)
                    } catch (_: VerificationSessionCorruptedException) {
                        corrupted.incrementAndGet()
                    }
                    reads.incrementAndGet()
                }
            }
        }
        repeat(300) { repository.update(session.id) { statusReason = "write $it" } }
        writing.set(false)
        readers.awaitAll()

        assertEquals(0, corrupted.get(), "${corrupted.get()} of ${reads.get()} reads did not decrypt")
    }

    @Test
    fun `concurrent claims from two encrypting replicas let exactly one win per session`() = runBlocking {
        val winners = RedisTestServer.storePool().use { first ->
            RedisTestServer.storePool().use { second ->
                val replicas = listOf(first, second).map { RedisVerificationSessionRepository(it, AesGcmSessionValueCodec(oldKey)) }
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

    // --- The ACL. This proves that the tests above ran under it. ---

    @Test
    fun `the encrypting store's Redis user cannot run a script`() {
        assertFailsWith<JedisDataException> { pool.eval("return 1") }
    }
}
