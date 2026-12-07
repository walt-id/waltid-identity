package id.walt.issuer2.repository.openid4vci

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.InMemoryPersistence
import id.walt.commons.persistence.RedisPersistence
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vci.dpop.DPoPProofReplayRepository
import id.walt.openid4vci.dpop.InMemoryDPoPProofReplayRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import redis.clients.jedis.UnifiedJedis
import redis.clients.jedis.params.SetParams

internal class ConfiguredDPoPProofReplayRepository(issuer: String) : AutoCloseable {
    private val storage = ConfiguredPersistence<String>("issuer2_dpop_replay", encoding = { it }, decoding = { it })
    val repository = when (val backend = storage.underlyingPersistence) {
        is InMemoryPersistence -> InMemoryDPoPProofReplayRepository()
        is RedisPersistence -> redisDPoPProofReplayRepository(backend.pool, issuer)
        else -> error("Unsupported DPoP replay persistence")
    }

    override fun close() = storage.close()
}

internal fun redisDPoPProofReplayRepository(pool: UnifiedJedis, issuer: String): DPoPProofReplayRepository {
    val prefix = "issuer2_dpop_replay:" + ShaUtils.calculateSha256Base64Url(issuer) + ":"
    return DPoPProofReplayRepository { replayKey, _, retainUntil ->
        withContext(Dispatchers.IO) {
            // One key and one command work identically on standalone Redis and Redis Cluster.
            pool.set(prefix + replayKey, "1", SetParams.setParams().nx().pxAt(retainUntil.toEpochMilliseconds())) == "OK"
        }
    }
}
