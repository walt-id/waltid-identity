package id.walt.verifier2

import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.persistence.connectRedisPool
import id.walt.verifier2.data.Verification2Session
import io.klogging.noCoLogger
import kotlinx.serialization.json.Json
import redis.clients.jedis.Jedis
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.exceptions.JedisException
import kotlin.time.Clock

private val log = noCoLogger("RedisVerificationSessionRepository")

/** Every key starts with this prefix, so that a Redis ACL key pattern such as `~verifier2_*` can confine the service. */
const val VERIFICATION_SESSION_KEY_PREFIX = "verifier2_sessions:"

private val VERSION_FIELD = "version".encodeToByteArray()
private val SESSION_FIELD = "session".encodeToByteArray()

/** Redis refuses an expiry past `LLONG_MAX` milliseconds since the epoch. Half of it is 146 million years. */
private const val MAX_TTL_MILLIS = Long.MAX_VALUE / 2

/**
 * Writes default values too. Several defaults of [Verification2Session] read the clock, so an omitted field would
 * take the time of the read. Explicit nulls stay on, so a null expiry does not decode as the default.
 *
 * Unknown keys are ignored, so that an older replica reads a session that a newer image wrote during a rolling
 * update or after a rollback. The cost: if that older replica writes the session back, it drops the field it does
 * not know.
 */
private val storageJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

/**
 * Picks the session store from the `persistence` feature, so that replicas share sessions when it names Redis.
 *
 * `memory`, which is also what a disabled feature reports, keeps the bounded in-memory store. The Redis store
 * writes each value through [codec], which [configuredSessionValueCodec] takes from the `session-encryption` feature.
 * [codec] has no default, so a caller that omits it fails to compile and cannot store plaintext by accident.
 */
fun sessionRepositoryFor(
    persistence: PersistenceConfiguration,
    config: OSSVerifier2ServiceConfig?,
    codec: VerificationSessionValueCodec,
): VerificationSessionRepository = when (persistence.type) {
    "memory" -> {
        // The in-memory store serialises nothing, so an operator who asked for encryption would get none.
        require(codec === VerificationSessionValueCodec.Identity) {
            "The session-encryption feature needs persistence type \"redis\". The in-memory store writes no value to encrypt."
        }
        inMemorySessionRepositoryFor(config)
    }

    "redis" -> RedisVerificationSessionRepository(connectRedisPool(persistence), codec).also {
        val encoding = if (codec === VerificationSessionValueCodec.Identity) "not encrypted" else "encrypted: $codec"
        log.info { "Verification sessions are stored in Redis under $VERIFICATION_SESSION_KEY_PREFIX, $encoding" }
    }
    // JedisCluster refuses transactions, and a WATCH must run on the node that owns the key.
    "redis-cluster" -> throw IllegalArgumentException(
        "verifier-api2 cannot store sessions in Redis Cluster: its compare-and-set needs WATCH/MULTI/EXEC on one " +
                "node. Use persistence type \"redis\" or \"memory\"."
    )

    else -> throw IllegalArgumentException("Unknown persistence type ${persistence.type}")
}

/**
 * Stores each session in a Redis hash at `verifier2_sessions:<id>`, so that every replica sees the same sessions.
 *
 * The hash holds a `version` field and the encoded `session`. The version stays outside the encoded value, so a
 * [codec] that encrypts changes neither the compare-and-set nor the layout. Compare-and-set uses WATCH/MULTI/EXEC on
 * one pooled connection, not a Lua script, so that a Redis user without scripting permission can run the store.
 *
 * The key expires at [Verification2Session.persistenceExpirationDate]: the request expiry while the session is
 * unused, and the retention date once it is used. Each write sets the TTL in the same MULTI as the value, so no
 * write can leave a session without its expiry.
 *
 * The session is serialised as JSON. [Verification2Session.crypto2EphemeralDecryptionKey] is `@Transient`, so a
 * session read back decrypts a response with [Verification2Session.ephemeralDecryptionKey], which holds the same key.
 */
class RedisVerificationSessionRepository internal constructor(
    private val redis: JedisPooled,
    private val codec: VerificationSessionValueCodec,
    /** Runs between the version check and MULTI. Tests use it to land a concurrent write inside the WATCH. */
    private val beforeCommit: (sessionId: String) -> Unit,
) : VerificationSessionRepository {

    constructor(
        redis: JedisPooled,
        codec: VerificationSessionValueCodec,
    ) : this(redis, codec, {})

    override suspend fun create(session: Verification2Session): VerificationSessionSnapshot = redisCall(session.id) {
        val encoded = encode(session.id, 0, session)
        watching(session.id) { jedis ->
            if (jedis.exists(key(session.id))) throw DuplicateVerificationSessionException(session.id)
            beforeCommit(session.id)
            // EXEC aborts when another create committed this id after the EXISTS.
            if (!commit(jedis, session, 0, encoded)) throw DuplicateVerificationSessionException(session.id)
        }
        VerificationSessionSnapshot(session.copyForStorage(), 0)
    }

    override suspend fun get(sessionId: String): VerificationSessionSnapshot? = redisCall(sessionId) {
        // One HMGET, so that a concurrent write cannot pair this version with another version's value. The AES-GCM
        // codec binds each value to its version, so such a pair would not decrypt.
        val (version, stored) = redis.hmget(key(sessionId), VERSION_FIELD, SESSION_FIELD)
        when {
            version == null && stored == null -> null
            version == null || stored == null ->
                throw VerificationSessionCorruptedException("Verification session '$sessionId' has no version or no value")

            // The key can outlive the expiry by up to 1 ms, or by the clock difference to Redis.
            else -> decode(sessionId, version, stored).takeUnless { it.session.isExpired() }
        }
    }

    override suspend fun compareAndSet(
        sessionId: String,
        expectedVersion: Long,
        session: Verification2Session,
    ): VerificationSessionSnapshot = redisCall(sessionId) {
        val nextVersion = expectedVersion + 1
        val encoded = encode(sessionId, nextVersion, session)
        watching(sessionId) { jedis ->
            val current = jedis.version(sessionId) ?: throw VerificationSessionNotFoundException(sessionId)
            if (current != expectedVersion) throw StaleVerificationSessionException(sessionId, expectedVersion, current)
            check(session.id == sessionId) { "Session id cannot be changed" }
            beforeCommit(sessionId)
            if (!commit(jedis, session, nextVersion, encoded)) {
                // EXEC aborted: another replica changed or removed the session after the WATCH.
                val actual = jedis.version(sessionId) ?: throw VerificationSessionNotFoundException(sessionId)
                throw StaleVerificationSessionException(sessionId, expectedVersion, actual)
            }
        }
        VerificationSessionSnapshot(session.copyForStorage(), nextVersion)
    }

    override suspend fun delete(sessionId: String): Boolean = redisCall(sessionId) { redis.del(key(sessionId)) > 0 }

    /** Writes the value, its version and its TTL in one MULTI. Returns false when EXEC aborts on the WATCH. */
    private fun commit(jedis: Jedis, session: Verification2Session, version: Long, encoded: ByteArray): Boolean {
        val key = key(session.id)
        val transaction = jedis.multi()
        transaction.hset(key, mapOf(VERSION_FIELD to version.toString().encodeToByteArray(), SESSION_FIELD to encoded))
        val expiresAt = session.persistenceExpirationDate()
        if (expiresAt == null) {
            transaction.persist(key)
        } else {
            transaction.pexpire(key, (expiresAt - Clock.System.now()).inWholeMilliseconds.coerceIn(1, MAX_TTL_MILLIS))
        }
        val results = transaction.exec() ?: return false
        results.filterIsInstance<JedisException>().firstOrNull()?.let { throw it }
        return true
    }

    /**
     * Runs [block] on one pooled connection that WATCHes the session's key. EXEC ends the WATCH. On any other exit,
     * resetState() sends UNWATCH, so that the connection goes back to the pool without it.
     */
    private inline fun <T> watching(sessionId: String, block: (Jedis) -> T): T =
        Jedis(redis.pool.resource).use { jedis ->
            jedis.watch(key(sessionId))
            try {
                block(jedis)
            } finally {
                if (!jedis.connection.isBroken) jedis.resetState()
            }
        }

    private fun Jedis.version(sessionId: String): Long? = hget(key(sessionId), VERSION_FIELD)?.let { parseVersion(sessionId, it) }

    private fun parseVersion(sessionId: String, stored: ByteArray): Long = stored.decodeToString().let {
        it.toLongOrNull() ?: throw VerificationSessionCorruptedException("Verification session '$sessionId' has version '$it'")
    }

    private fun encode(sessionId: String, version: Long, session: Verification2Session): ByteArray =
        codec.encode(sessionId, version, storageJson.encodeToString(Verification2Session.serializer(), session).encodeToByteArray())

    private fun decode(sessionId: String, versionBytes: ByteArray, stored: ByteArray): VerificationSessionSnapshot {
        val version = parseVersion(sessionId, versionBytes)
        val session = try {
            val json = codec.decode(sessionId, version, stored).decodeToString()
            storageJson.decodeFromString(Verification2Session.serializer(), json)
        } catch (cause: UndecodableSessionValueException) {
            throw VerificationSessionCorruptedException("Verification session '$sessionId' cannot be decoded", cause)
        } catch (cause: IllegalArgumentException) { // SerializationException is one
            throw VerificationSessionCorruptedException("Verification session '$sessionId' cannot be read", cause)
        }
        return VerificationSessionSnapshot(session, version)
    }

    private inline fun <T> redisCall(sessionId: String, block: () -> T): T = try {
        block()
    } catch (cause: JedisException) {
        throw VerificationSessionRepositoryUnavailableException("Redis could not serve verification session '$sessionId'", cause)
    }

    private fun Verification2Session.isExpired(): Boolean =
        persistenceExpirationDate()?.let { it < Clock.System.now() } == true

    private fun key(sessionId: String): ByteArray = "$VERIFICATION_SESSION_KEY_PREFIX$sessionId".encodeToByteArray()
}
