package id.walt.issuer2.repository.openid4vci

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.repository.replay.ProofReplayNamespace
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import redis.clients.jedis.ConnectionPoolConfig
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.JedisCluster
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.UnifiedJedis
import redis.clients.jedis.params.SetParams
import java.time.Duration
import kotlin.time.Instant

internal class ConfiguredProofReplayRepository(issuer: String) : ProofReplayRepository, AutoCloseable {
    private val redis = ConfiguredPersistence.configuredBackend.takeUnless { it.type == "memory" }
        ?.let(::createReplayRedisClient)
    private val delegate = redis?.let { redisProofReplayRepository(it, issuer) } ?: InMemoryProofReplayRepository()

    override suspend fun recordIfUnused(
        namespace: ProofReplayNamespace,
        replayKey: String,
        now: Instant,
        retainUntil: Instant,
    ): Boolean =
        delegate.recordIfUnused(namespace, replayKey, now, retainUntil)

    override fun close() {
        redis?.close()
    }
}

internal fun createReplayRedisClient(config: PersistenceConfiguration): UnifiedJedis {
    val nodes = config.nodes.orEmpty().map { HostAndPort(it.host, it.port) }
    require(nodes.isNotEmpty()) { "Redis replay storage requires at least one node" }
    val client = DefaultJedisClientConfig.builder().user(config.user).password(config.password).build()
    // Configure the pool at creation so newly discovered cluster nodes also bound connection acquisition.
    val poolConfig = ConnectionPoolConfig().apply { setMaxWait(Duration.ofSeconds(5)) }
    return when (config.type) {
        "redis" -> JedisPooled(nodes.single(), client, poolConfig)
        "redis-cluster" -> JedisCluster(nodes.toSet(), client, poolConfig)
        else -> error("Unsupported proof replay persistence: ${config.type}")
    }
}

internal fun redisProofReplayRepository(pool: UnifiedJedis, issuer: String): ProofReplayRepository {
    val prefix = "issuer2_proof_replay:" + ShaUtils.calculateSha256Base64Url(issuer) + ":"
    return ProofReplayRepository { namespace, replayKey, _, retainUntil ->
        withContext(Dispatchers.IO) {
            // One key and one command work identically on standalone Redis and Redis Cluster.
            val key = prefix + namespace.storageKey(replayKey)
            pool.set(key, "1", SetParams.setParams().nx().pxAt(retainUntil.toEpochMilliseconds())) == "OK"
        }
    }
}
