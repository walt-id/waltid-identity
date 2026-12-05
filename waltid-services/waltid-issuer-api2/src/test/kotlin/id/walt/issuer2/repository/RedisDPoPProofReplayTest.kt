package id.walt.issuer2.repository

import id.walt.commons.testing.checkDPoPReplayAcrossReplicas
import id.walt.issuer2.repository.openid4vci.redisDPoPProofReplayRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.JedisCluster
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.UnifiedJedis
import java.net.InetAddress
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

@Tag("redis")
class RedisDPoPProofReplayTest {
    @Test
    fun standalone() = runBlocking {
        container().use { redis ->
            redis.start()
            checkReplicas { JedisPooled(redis.host, redis.firstMappedPort) }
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
            checkReplicas { JedisCluster(HostAndPort(redis.host, redis.firstMappedPort)) }
        }
    }

    private fun container() = GenericContainer("redis:7-alpine").withExposedPorts(6379)
        .waitingFor(Wait.forSuccessfulCommand("redis-cli ping"))

    private suspend fun checkReplicas(client: () -> UnifiedJedis) {
        val issuer = "https://issuer.example/openid4vci"
        client().use { first ->
            val repository = redisDPoPProofReplayRepository(first, issuer)
            client().use { second ->
                val replica = redisDPoPProofReplayRepository(second, issuer)
                client().use { third ->
                    checkDPoPReplayAcrossReplicas(repository, replica) { redisDPoPProofReplayRepository(third, issuer) }
                }
                val now = Clock.System.now()
                val otherIssuer = redisDPoPProofReplayRepository(second, "https://other.example/openid4vci")
                assertTrue(repository.recordIfUnused("scope-check", now, now + 60.seconds))
                assertTrue(otherIssuer.recordIfUnused("scope-check", now, now + 60.seconds))
            }
        }
    }
}
