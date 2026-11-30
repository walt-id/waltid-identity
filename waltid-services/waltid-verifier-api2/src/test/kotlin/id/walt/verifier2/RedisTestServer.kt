package id.walt.verifier2

import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.persistence.PersistenceNode
import id.walt.commons.persistence.connectRedisPool
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.Jedis
import redis.clients.jedis.JedisPooled
import kotlin.uuid.Uuid

/**
 * The Redis that the tests tagged `redis` use: one Testcontainers container for the whole `redisTest` run, the image
 * that issuer2's Redis tests use. The admin connection is the container's default user.
 *
 * The store runs as a user that holds only read, write, keyspace, connection and transaction commands, with no
 * scripting, on keys under `verifier2_`. So a test fails when the store runs a script or writes a key outside its
 * prefix. The admin connection only creates the users and reads what the store wrote.
 */
object RedisTestServer {
    private val container: GenericContainer<*> = GenericContainer("redis:7-alpine")
        .withExposedPorts(6379)
        .waitingFor(Wait.forSuccessfulCommand("redis-cli ping"))
        .also { redis ->
            redis.start()
            // Ryuk removes the container when it runs; this also removes it when Ryuk is disabled.
            Runtime.getRuntime().addShutdownHook(Thread { redis.stop() })
        }
    private val host = container.host
    private val port = container.getMappedPort(6379)

    private val storeCommands = listOf(
        "-@all", "+@read", "+@write", "+@keyspace", "+@connection", "+@transaction", "-@scripting", "-@dangerous",
    )

    private const val STORE_USER = "verifier2-store-test"

    /** The store user without PEXPIRE and PERSIST, so that the TTL write of a commit fails. */
    private const val NO_TTL_USER = "verifier2-store-test-no-ttl"

    private val password = Uuid.random().toString()

    fun admin(): Jedis = Jedis(HostAndPort(host, port))

    private val users: Unit by lazy {
        admin().use {
            it.aclSetUser(STORE_USER, "reset", "on", ">$password", "~verifier2_*", *storeCommands.toTypedArray())
            it.aclSetUser(NO_TTL_USER, "reset", "on", ">$password", "~verifier2_*", *storeCommands.toTypedArray(), "-pexpire", "-persist")
        }
        Unit
    }

    /** A new pool for the store user, as one replica holds. */
    fun storePool(): JedisPooled = pool(STORE_USER)

    fun noTtlPool(): JedisPooled = pool(NO_TTL_USER)

    /** One shared pool for tests that need only one replica. */
    val sharedStorePool: JedisPooled by lazy { storePool() }

    /** The `persistence` settings that connect as the store user, as `persistence.conf` would give them. */
    fun storePersistence(): PersistenceConfiguration = persistence(STORE_USER)

    private fun pool(user: String): JedisPooled = connectRedisPool(persistence(user))

    private fun persistence(user: String): PersistenceConfiguration {
        users
        return PersistenceConfiguration(
            type = "redis",
            nodes = listOf(PersistenceNode(host, port)),
            user = user,
            password = password,
        )
    }

    fun key(sessionId: String) = "$VERIFICATION_SESSION_KEY_PREFIX$sessionId"
}
