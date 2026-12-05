package id.walt.issuer2.repository.openid4vci

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.InMemoryPersistence
import id.walt.openid4vci.clientauth.attestation.ClientAttestationProofReplayStore
import id.walt.openid4vci.clientauth.attestation.InMemoryClientAttestationProofReplayStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

internal class ConfiguredClientAttestationProofReplayStore : ClientAttestationProofReplayStore, AutoCloseable {
    private val persistence = ConfiguredPersistence<String>(
        discriminator = "issuer2_client_attestation_proofs",
        encoding = { it },
        decoding = { it },
    )
    private val inMemory = if (persistence.underlyingPersistence is InMemoryPersistence<*>) {
        InMemoryClientAttestationProofReplayStore()
    } else null

    override suspend fun recordIfNew(proofId: String, expiresAt: Instant): Boolean =
        inMemory?.recordIfNew(proofId, expiresAt) ?: withContext(Dispatchers.IO) {
            val ttl = ttlUntil(expiresAt)
            ttl.isPositive() && persistence.compareAndSet(
                proofId, expected = null, replacement = "used", ttl = ttl + 1.milliseconds,
            )
        }

    override fun close() = persistence.close()
}
