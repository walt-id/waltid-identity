package id.walt.issuer2.repository

import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.persistence.PersistenceNode
import id.walt.commons.testing.checkAuthorizationGrantStorage
import id.walt.issuer2.repository.openid4vci.ConfiguredAuthorizationCodeRepository
import id.walt.commons.testing.checkProofReplayAcrossReplicas
import id.walt.issuer2.repository.openid4vci.ConfiguredRefreshTokenRepository
import id.walt.issuer2.repository.openid4vci.checkConcurrentRefreshRotation
import id.walt.issuer2.repository.openid4vci.testRefreshRecord
import id.walt.issuer2.repository.openid4vci.createReplayRedisClient
import id.walt.issuer2.repository.openid4vci.redisProofReplayRepository
import id.walt.openid4vci.repository.replay.ProofReplayNamespace
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import redis.clients.jedis.exceptions.JedisAccessControlException
import java.net.InetAddress
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

@Tag("redis")
class RedisProofReplayTest {
    @Test
    fun standalone() = runBlocking {
        container().use { redis ->
            redis.start()
            checkReplicas(redis, "redis")
        }
    }

    @Test
    fun cluster() = runBlocking {
        container().withCommand("redis-server", "--cluster-enabled", "yes").use { redis ->
            redis.start()
            fun command(vararg args: String) = redis.execInContainer("redis-cli", *args).stdout.trim()
            assertEquals("OK", command("CONFIG", "SET", "cluster-announce-ip", InetAddress.getByName(redis.host).hostAddress))
            assertEquals("OK", command("CONFIG", "SET", "cluster-announce-port", redis.firstMappedPort.toString()))
            assertEquals("OK", command("CLUSTER", "ADDSLOTSRANGE", "0", "16383"))
            withTimeout(15.seconds) {
                while ("cluster_state:ok" !in command("CLUSTER", "INFO")) delay(100)
            }
            checkReplicas(redis, "redis-cluster")
        }
    }

    private fun container() = GenericContainer("redis:7-alpine").withExposedPorts(6379)
        .waitingFor(Wait.forSuccessfulCommand("redis-cli ping"))

    private suspend fun checkReplicas(redis: GenericContainer<*>, type: String) {
        val config = PersistenceConfiguration(type = type, nodes = listOf(PersistenceNode(redis.host, redis.firstMappedPort)))
        ConfiguredAuthorizationCodeRepository("issuer", config).use { first ->
            ConfiguredAuthorizationCodeRepository("issuer", config).use { second -> checkAuthorizationGrantStorage(first, second) }
        }
        ConfiguredRefreshTokenRepository(config).use { first ->
            ConfiguredRefreshTokenRepository(config).use { second -> checkConcurrentRefreshRotation(first, second) }
            if (type == "redis") checkFailedSuccessorWrite(redis, config, first)
        }
        fun client() = createReplayRedisClient(config)
        val issuer = "https://issuer.example/openid4vci"
        client().use { first ->
            val repository = redisProofReplayRepository(first, issuer)
            client().use { second ->
                val replica = redisProofReplayRepository(second, issuer)
                client().use { third ->
                    checkProofReplayAcrossReplicas(repository, replica) { redisProofReplayRepository(third, issuer) }
                }
                val now = Clock.System.now()
                val otherIssuer = redisProofReplayRepository(second, "https://other.example/openid4vci")
                assertTrue(repository.recordIfUnused(ProofReplayNamespace.DPOP, "scope-check", now, now + 60.seconds))
                assertTrue(otherIssuer.recordIfUnused(ProofReplayNamespace.DPOP, "scope-check", now, now + 60.seconds))
            }
        }
    }

    private suspend fun checkFailedSuccessorWrite(
        redis: GenericContainer<*>,
        config: PersistenceConfiguration,
        reader: ConfiguredRefreshTokenRepository,
    ) {
        val record = testRefreshRecord("old")
        val replacement = testRefreshRecord("successor")
        reader.save(record)
        // Allow this client to consume the predecessor and read every key, but deny successor writes.
        val acl = redis.execInContainer("redis-cli", "ACL", "SETUSER", "rotation-test", "on", ">test-only",
            "+@all", "%R~*", "%RW~issuer2_refresh_tokens:${record.tokenSignature}")
        assertEquals("OK", acl.stdout.trim())
        ConfiguredRefreshTokenRepository(config.copy(user = "rotation-test", password = "test-only")).use { writer ->
            assertFailsWith<JedisAccessControlException> { writer.rotate(record.tokenSignature, replacement) }
        }
        assertFalse(reader.get(record.tokenSignature)!!.active)
        assertNull(reader.rotate(record.tokenSignature, replacement))
        assertNull(reader.get(replacement.tokenSignature))
    }
}
