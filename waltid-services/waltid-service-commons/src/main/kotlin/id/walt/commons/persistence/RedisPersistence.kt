package id.walt.commons.persistence

import redis.clients.jedis.UnifiedJedis
import redis.clients.jedis.JedisCluster
import redis.clients.jedis.Jedis
import redis.clients.jedis.params.ScanParams
import redis.clients.jedis.resps.ScanResult
import redis.clients.jedis.exceptions.JedisConnectionException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class RedisPersistence<V>(
    discriminator: String,
    defaultExpiration: Duration? = null,
    val encoding: (V) -> String,
    val decoding: (String) -> V,
    val pool: UnifiedJedis,
) : Persistence<V>(discriminator, defaultExpiration) {

    override operator fun get(id: String): V? =
        pool.get("$discriminator:$id")?.let { decoding.invoke(it) }

    override operator fun set(id: String, value: V) {
        set(id, value, defaultExpiration)
    }

    override fun set(id: String, value: V, ttl: Duration?) {
        val effectiveTtl = ttl ?: defaultExpiration

        if (effectiveTtl != null && effectiveTtl != Duration.INFINITE) {
            if (effectiveTtl <= Duration.ZERO) {
                remove(id)
                return
            }
            // Redis accepts integer milliseconds. Keep the key through the caller's deadline.
            val wholeMillis = effectiveTtl.inWholeMilliseconds
            val ttlMillis = if (effectiveTtl > wholeMillis.milliseconds) wholeMillis + 1 else wholeMillis
            pool.psetex("$discriminator:$id", ttlMillis, encoding.invoke(value))
        } else
            pool["$discriminator:$id"] = encoding.invoke(value)
    }

    override fun remove(id: String) {
        pool.del("$discriminator:$id")
    }

    override fun getAndRemove(id: String): V? =
        pool.getDel("$discriminator:$id")?.let { decoding.invoke(it) }

    override fun compareAndSet(id: String, expected: V?, replacement: V, ttl: Duration?): Boolean {
        val milliseconds = (ttl ?: defaultExpiration)?.takeUnless { it == Duration.INFINITE }
            ?.inWholeMilliseconds?.coerceAtLeast(1)
        return compareAndSet(id, expected, replacement, "PX", milliseconds, null)
    }

    override fun compareAndSetUntil(id: String, expected: V?, replacement: V, expectedUntil: Instant?, expiresAt: Instant): Boolean {
        // Redis stores expirations in milliseconds. Round up so a live token keeps its grant for its full lifetime.
        val floor = expiresAt.toEpochMilliseconds()
        val millis = if (floor < Long.MAX_VALUE && expiresAt.nanosecondsOfSecond % 1_000_000 != 0) floor + 1 else floor
        return compareAndSet(id, expected, replacement, "PXAT", millis.coerceAtLeast(1), expectedUntil)
    }

    private fun compareAndSet(id: String, expected: V?, replacement: V, expiryMode: String, millis: Long?, expectedUntil: Instant?): Boolean {
        val key = "$discriminator:$id"
        val existing = pool.get(key)
        // Preserve the original bytes for legacy records whose decoder supplies new default fields.
        if (existing == null && expected != null) return false
        if (existing != null && (expected == null || encoding(decoding(existing)) != encoding(expected))) return false
        val script = """
            local current = redis.call('GET', KEYS[1])
            if ARGV[1] == 'absent' then
                if current then return 0 end
            elseif current ~= ARGV[2] then return 0 end
            if ARGV[6] ~= '' then
                local now = redis.call('TIME')
                local seconds = tonumber(now[1])
                local deadline = tonumber(ARGV[6])
                if seconds > deadline or (seconds == deadline and tonumber(now[2]) * 1000 >= tonumber(ARGV[7])) then return 0 end
            end
            if ARGV[5] ~= '' then redis.call('SET', KEYS[1], ARGV[3], ARGV[4], ARGV[5])
            else redis.call('SET', KEYS[1], ARGV[3]) end
            return 1
        """.trimIndent()
        return pool.eval(script, listOf(key), listOf(
            if (existing == null) "absent" else "present", existing.orEmpty(), encoding(replacement), expiryMode,
            millis?.toString().orEmpty(), expectedUntil?.epochSeconds?.toString().orEmpty(), expectedUntil?.nanosecondsOfSecond?.toString().orEmpty(),
        )) == 1L
    }

    override fun retainForAtLeast(id: String, ttl: Duration): Boolean {
        if (ttl == Duration.INFINITE) {
            return pool.eval(
                "if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end; redis.call('PERSIST', KEYS[1]); return 1",
                listOf("$discriminator:$id"), emptyList(),
            ) == 1L
        }
        val script = """
            local remaining = redis.call('PTTL', KEYS[1])
            if remaining == -2 then return 0 end
            if remaining >= 0 and remaining < tonumber(ARGV[1]) then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return 1
        """.trimIndent()
        return pool.eval(script, listOf("$discriminator:$id"), listOf(ttl.inWholeMilliseconds.coerceAtLeast(1).toString())) == 1L
    }

    override fun contains(id: String): Boolean = pool.exists("$discriminator:$id")

    override fun listAllKeys(): Set<String> = scanKeys()
        .map { it.removePrefix("$discriminator:") }
        .toSet()

    override fun getAll(): Sequence<V> {
        return scanKeys().asSequence().mapNotNull { key -> pool.get(key)?.let(decoding) }
    }

    override fun listAdd(id: String, value: V, ttl: Duration?) {
        pool.sadd("$discriminator:$id", value.toString())

        val effectiveTtl = ttl ?: defaultExpiration
        if (effectiveTtl != null && effectiveTtl != Duration.INFINITE) {
            if (effectiveTtl <= Duration.ZERO) {
                remove(id)
                return
            }
            pool.expire("$discriminator:$id", effectiveTtl.inWholeSeconds.coerceAtLeast(1))
        } else if (effectiveTtl == Duration.INFINITE) {
            pool.persist("$discriminator:$id")
        }
    }

    override fun listSize(id: String): Int = pool.scard("$discriminator:$id").toInt()

    private fun scanKeys(): Set<String> = when (pool) {
        is JedisCluster -> {
            val masterAddresses = redisClusterMasterAddresses(clusterTopology(pool))
            pool.clusterNodes
                .filterKeys { node -> masterAddresses.any(node::contains) }
                .values
                .flatMapTo(mutableSetOf()) { nodePool ->
                    Jedis(nodePool.resource).use { client ->
                        scanNode { cursor, params -> client.scan(cursor, params) }
                    }
                }
        }
        else -> scanNode { cursor, params -> pool.scan(cursor, params) }
    }

    private fun clusterTopology(cluster: JedisCluster): String {
        var lastFailure: JedisConnectionException? = null
        for (nodePool in cluster.clusterNodes.values) {
            try {
                return Jedis(nodePool.resource).use(Jedis::clusterNodes)
            } catch (cause: JedisConnectionException) {
                lastFailure = cause
            }
        }
        throw lastFailure ?: JedisConnectionException("Redis cluster has no nodes")
    }

    private fun scanNode(scanCall: (String, ScanParams) -> ScanResult<String>): Set<String> {
        val keys = mutableSetOf<String>()
        var cursor = ScanParams.SCAN_POINTER_START
        do {
            val scan = scanCall(cursor, ScanParams().match("$discriminator:*"))
            keys += scan.result
            cursor = scan.cursor
        } while (cursor != ScanParams.SCAN_POINTER_START)
        return keys
    }
}

internal fun redisClusterMasterAddresses(topology: String): Set<String> =
    topology.lineSequence().mapNotNull { line ->
        val fields = line.split(' ')
        val flags = fields.getOrNull(2)?.split(',').orEmpty()
        fields.getOrNull(1)?.substringBefore('@')?.takeIf { "master" in flags }
    }.toSet()
