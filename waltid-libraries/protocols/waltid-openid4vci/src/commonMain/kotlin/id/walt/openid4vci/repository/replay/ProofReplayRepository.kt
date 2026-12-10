package id.walt.openid4vci.repository.replay

import kotlin.time.Instant

/** Separates verified proof identifiers that have independent replay rules. */
enum class ProofReplayNamespace(private val prefix: String) {
    DPOP("dpop"),
    CLIENT_ATTESTATION_POP("client-attestation-pop");

    fun storageKey(replayKey: String): String = "$prefix:$replayKey"
}

/** Stores verified proof identifiers for one issuer. Replicas share the same repository. */
fun interface ProofReplayRepository {
    /**
     * Atomically claims [replayKey] in [namespace] until the exclusive, whole-second [retainUntil].
     * The verifier supplies the key and includes its clock margin in the deadline.
     * Returns false for an existing live claim and throws when storage is unavailable.
     */
    suspend fun recordIfUnused(
        namespace: ProofReplayNamespace,
        replayKey: String,
        now: Instant,
        retainUntil: Instant,
    ): Boolean
}
