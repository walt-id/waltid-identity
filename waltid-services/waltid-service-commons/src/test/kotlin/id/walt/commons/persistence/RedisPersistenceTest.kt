package id.walt.commons.persistence

import redis.clients.jedis.UnifiedJedis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.microseconds

class RedisPersistenceTest {
    @Test
    fun `default and explicit expiry round up to the next millisecond`() {
        val writes = mutableListOf<Pair<String, Long>>()
        val redis = object : UnifiedJedis() {
            override fun psetex(key: String, milliseconds: Long, value: String): String {
                writes.add(key to milliseconds)
                return "OK"
            }
        }

        redis.use {
            val ttl = 60_990_500.microseconds
            val withDefault = RedisPersistence<String>("default", ttl, { it }, { it }, redis)
            val withoutDefault = RedisPersistence<String>("explicit", null, { it }, { it }, redis)
            withDefault["key"] = "value"
            withoutDefault.set("key", "value", ttl)
        }

        assertEquals(listOf("default:key" to 60_991L, "explicit:key" to 60_991L), writes)
    }

    @Test
    fun `cluster topology selects masters and ignores replicas`() {
        val topology = """
            id-a 10.0.0.1:6379@16379 master - 0 0 1 connected 0-8191
            id-b 10.0.0.2:6379@16379 slave id-a 0 0 2 connected
            id-c 10.0.0.3:6379@16379 myself,master - 0 0 3 connected 8192-16383
            id-d 10.0.0.4:6379@16379 slave,fail id-c 0 0 4 disconnected
        """.trimIndent()

        assertEquals(setOf("10.0.0.1:6379", "10.0.0.3:6379"), redisClusterMasterAddresses(topology))
    }
}
