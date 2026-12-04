package id.walt.issuer2.repository

import id.walt.commons.testing.checkDPoPReplayAcrossReplicas
import id.walt.issuer2.repository.openid4vci.redisDPoPProofReplayRepository
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.UnifiedJedis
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
