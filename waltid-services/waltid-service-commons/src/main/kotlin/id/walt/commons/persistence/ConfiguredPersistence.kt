package id.walt.commons.persistence

import id.walt.commons.config.ConfigManager
import id.walt.commons.featureflag.CommonsFeatureCatalog
import id.walt.commons.featureflag.FeatureManager
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.JedisCluster
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.UnifiedJedis
import kotlin.time.Duration

class ConfiguredPersistence<V : Any>(
    discriminator: String,
    defaultExpiration: Duration,
    val encoding: (V) -> String,
    val decoding: (String) -> V,
) : Persistence<V>(discriminator, defaultExpiration), AutoCloseable {

    /** A configured store without expiry, for records whose lifetime is not a session TTL. */
    constructor(discriminator: String, encoding: (V) -> String, decoding: (String) -> V) :
        this(discriminator, Duration.INFINITE, encoding, decoding)

    companion object {
        private val config =
            if (FeatureManager.isFeatureEnabled(CommonsFeatureCatalog.persistenceFeature)) ConfigManager.getConfig<PersistenceConfiguration>() else PersistenceConfiguration()

        /** The settings that every store in this process uses: the `persistence` config, or `memory` when the feature is off. */
        val configuration: PersistenceConfiguration get() = config
    }

    val underlyingPersistence: Persistence<V> = when (config.type) {
        "memory" -> InMemoryPersistence(discriminator, defaultExpiration)
        "redis", "redis-cluster" -> {
            // check(encoding != null && decoding != null) { "Redis persistence requires encoding and decoding function!" }
            check(config.nodes != null) { "Redis persistence requires defining at least 1 node!" }

            val nodes = config.nodes.map { HostAndPort(it.host, it.port) }.toSet().toMutableSet()
            if (config.type == "redis") check(config.nodes.size == 1) { "For none clustered Redis, exactly 1 node is required (have ${config.nodes.size})!" }

            val jedis: UnifiedJedis = when (config.type) {
                "redis" -> connectRedisPool(config)
                else -> JedisCluster(nodes, config.user, config.password)
            }

            RedisPersistence(discriminator, defaultExpiration.takeUnless { it.isInfinite() }, encoding, decoding, jedis)
        }

        else -> throw IllegalArgumentException("Unknown persistence type ${config.type}")
    }

    override fun close() {
        (underlyingPersistence as? RedisPersistence<*>)?.pool?.close()
    }

    override fun get(id: String): V? = underlyingPersistence[id]
    override fun remove(id: String) = underlyingPersistence.remove(id)
    override fun getAndRemove(id: String): V? = underlyingPersistence.getAndRemove(id)
    override fun compareAndSet(id: String, expected: V?, replacement: V, ttl: Duration?): Boolean =
        underlyingPersistence.compareAndSet(id, expected, replacement, ttl)

    override fun retainForAtLeast(id: String, ttl: Duration): Boolean = underlyingPersistence.retainForAtLeast(id, ttl)

    override fun contains(id: String): Boolean = underlyingPersistence.contains(id)
    override fun listAllKeys(): Set<String> = underlyingPersistence.listAllKeys()

    override fun getAll(): Sequence<V> = underlyingPersistence.getAll()
    override fun listSize(id: String): Int = underlyingPersistence.listSize(id)

    /**
     * Add a value to a list with a specified or default expiration.
     * @param id The key of the list
     * @param value The value to add
     * @param ttl Optional expiration duration. If null, defaultExpiration will be used
     */
    override fun listAdd(id: String, value: V, ttl: Duration?) = underlyingPersistence.listAdd(id, value, ttl)

    /**
     * Store a value with the default expiration.
     * @param id The key to store the value under
     * @param value The value to store
     */
    override operator fun set(id: String, value: V) {
        underlyingPersistence[id] = value
    }

    /**
     * Store a value with a specified expiration.
     * @param id The key to store the value under
     * @param value The value to store
     * @param ttl Expiration duration. If null, defaultExpiration will be used
     */
    override fun set(id: String, value: V, ttl: Duration?) = underlyingPersistence.set(id, value, ttl)

}

/**
 * The pooled client that a `redis` store builds from [config], for a store that needs its own connections.
 * A WATCH holds one connection from WATCH to EXEC, so such a store borrows it from [JedisPooled.getPool].
 */
fun connectRedisPool(config: PersistenceConfiguration): JedisPooled {
    require(config.type == "redis") { "A Redis connection pool needs persistence type \"redis\" (was \"${config.type}\")" }
    val node = requireNotNull(config.nodes?.singleOrNull()) {
        "For none clustered Redis, exactly 1 node is required (have ${config.nodes?.size ?: 0})!"
    }
    return JedisPooled(node.host, node.port, config.user, config.password)
}
