package id.walt.verifier2

import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.persistence.PersistenceNode
import id.walt.commons.persistence.connectRedisPool
import kotlinx.coroutines.test.runTest
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Which store the `persistence` feature selects, and how the Redis store fails. None of these needs a Redis. */
class VerificationSessionStoreSelectionTest {

    // Below every ephemeral range, so no test process takes it, and refused at once on Linux and macOS.
    // A bound socket that never listens would time out on macOS instead of refusing.
    private fun closedPort(): Int = 1

    private fun persistence(type: String) =
        PersistenceConfiguration(type = type, nodes = listOf(PersistenceNode("127.0.0.1", closedPort())))

    @Test
    fun `persistence type memory keeps the in-memory store`() {
        assertIs<InMemoryVerificationSessionRepository>(sessionRepositoryFor(PersistenceConfiguration(), null, VerificationSessionValueCodec.Identity))
    }

    @Test
    fun `the in-memory store keeps its configured limits`() {
        val config = OSSVerifier2ServiceConfig(urlPrefix = "https://verifier.example.com", urlHost = "openid4vp://authorize", maxInMemorySessions = 7)

        assertEquals(7, assertIs<InMemoryVerificationSessionRepository>(sessionRepositoryFor(PersistenceConfiguration(), config, VerificationSessionValueCodec.Identity)).maxSessions)
    }

    @Test
    fun `persistence type redis selects the Redis store`() {
        assertIs<RedisVerificationSessionRepository>(sessionRepositoryFor(persistence("redis"), null, VerificationSessionValueCodec.Identity))
    }

    @Test
    fun `persistence type redis-cluster fails at startup`() {
        assertFailsWith<IllegalArgumentException> { sessionRepositoryFor(persistence("redis-cluster"), null, VerificationSessionValueCodec.Identity) }
    }

    @Test
    fun `the in-memory store with an encrypting codec fails at startup`() {
        assertFailsWith<IllegalArgumentException> {
            sessionRepositoryFor(PersistenceConfiguration(), null, AesGcmSessionValueCodec(SessionEncryptionKey.parse("9e".repeat(32))))
        }
    }

    @Test
    fun `an unknown persistence type fails at startup`() {
        assertFailsWith<IllegalArgumentException> { sessionRepositoryFor(persistence("mongodb"), null, VerificationSessionValueCodec.Identity) }
    }

    // --- An outage. Nothing listens on the port, so every call fails to connect. ---

    @Test
    fun `the outage port refuses connections`() {
        // A timeout would throw SocketTimeoutException, so this fails unless the port refuses.
        Socket().use { assertFailsWith<ConnectException> { it.connect(InetSocketAddress("127.0.0.1", closedPort()), 1000) } }
    }

    private fun unreachable() = RedisVerificationSessionRepository(connectRedisPool(persistence("redis")), VerificationSessionValueCodec.Identity)

    @Test
    fun `get reports an unreachable Redis as unavailable`() = runTest {
        assertFailsWith<VerificationSessionRepositoryUnavailableException> { unreachable().get("any") }
    }

    @Test
    fun `create reports an unreachable Redis as unavailable`() = runTest {
        assertFailsWith<VerificationSessionRepositoryUnavailableException> { unreachable().create(verificationSession("any")) }
    }

    @Test
    fun `compare and set reports an unreachable Redis as unavailable`() = runTest {
        assertFailsWith<VerificationSessionRepositoryUnavailableException> {
            unreachable().compareAndSet("any", 0, verificationSession("any"))
        }
    }

    @Test
    fun `delete reports an unreachable Redis as unavailable`() = runTest {
        assertFailsWith<VerificationSessionRepositoryUnavailableException> { unreachable().delete("any") }
    }
}
