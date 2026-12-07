package id.walt.issuer2.repository.openid4vci

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.InMemoryPersistence
import id.walt.commons.persistence.RedisPersistence
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.repository.replay.ProofReplayNamespace
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import redis.clients.jedis.UnifiedJedis
import redis.clients.jedis.params.SetParams
import kotlin.time.Instant

internal class ConfiguredProofReplayRepository(issuer: String) : ProofReplayRepository, AutoCloseable {
    private val storage = ConfiguredPersistence<String>("issuer2_proof_replay", encoding = { it }, decoding = { it })
    private val delegate = when (val backend = storage.underlyingPersistence) {
        is InMemoryPersistence -> InMemoryProofReplayRepository()
        is RedisPersistence -> redisProofReplayRepository(backend.pool, issuer)
        else -> error("Unsupported proof replay persistence")
    }

    override suspend fun recordIfUnused(
        namespace: ProofReplayNamespace,
        replayKey: String,
        now: Instant,
        retainUntil: Instant,
    ): Boolean =
        delegate.recordIfUnused(namespace, replayKey, now, retainUntil)

    override fun close() = storage.close()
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
