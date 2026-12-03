package id.walt.commons.persistence

import kotlinx.serialization.Serializable
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.JedisCluster
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.UnifiedJedis
import javax.net.ssl.SSLParameters

@Serializable
data class PersistenceNode(
    val host: String, val port: Int,
)

@Serializable
@OptIn(ExperimentalVersionOverloading::class)
data class PersistenceConfiguration(
    val type: String = "memory", // memory, redis, redis-cluster
    val nodes: List<PersistenceNode>? = null,
    val user: String? = null,
    val password: String? = null,
    @IntroducedAt("1.4.0") val tls: Boolean? = null,
) {
    internal fun openRedisClient(): UnifiedJedis {
        require(!nodes.isNullOrEmpty()) { "Redis persistence requires at least one node" }
        val addresses = nodes.map { HostAndPort(it.host, it.port) }.toSet()
        val useTls = tls ?: (user != null || password != null)
        val client = DefaultJedisClientConfig.builder().user(user).password(password).ssl(useTls).apply {
            if (useTls) sslParameters(SSLParameters().apply { endpointIdentificationAlgorithm = "HTTPS" })
        }.build()
        return when (type) {
            "redis" -> {
                require(addresses.size == 1) { "Standalone Redis requires exactly one node" }
                JedisPooled(addresses.single(), client)
            }
            "redis-cluster" -> JedisCluster(addresses, client)
            else -> throw IllegalArgumentException("Unknown Redis persistence type $type")
        }
    }
}
