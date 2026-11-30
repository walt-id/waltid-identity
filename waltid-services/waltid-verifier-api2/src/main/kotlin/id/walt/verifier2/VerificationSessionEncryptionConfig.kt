package id.walt.verifier2

import id.walt.commons.config.ConfigManager
import id.walt.commons.featureflag.FeatureManager

/**
 * The keys of the `session-encryption` feature, from `config/session-encryption.conf`.
 *
 * [encryptionKey] encrypts new session values and decrypts. [encryptionKeyFallbacks] holds comma-separated keys
 * that only decrypt, so that values written before a key rotation stay readable until they expire. Each key is
 * 64 hex characters (32 bytes).
 */
data class VerificationSessionEncryptionConfig(
    val encryptionKey: String,
    val encryptionKeyFallbacks: String = "",
) {
    /** Throws [IllegalArgumentException] for a malformed key. The message never quotes a key. */
    fun codec(): AesGcmSessionValueCodec = AesGcmSessionValueCodec(
        SessionEncryptionKey.parse(encryptionKey),
        SessionEncryptionKey.parseList(encryptionKeyFallbacks),
    )

    // ConfigManager logs each config that it loads through toString.
    override fun toString(): String =
        "VerificationSessionEncryptionConfig(encryptionKey=[REDACTED], encryptionKeyFallbacks=[REDACTED])"
}

/** The codec that the `session-encryption` feature selects: AES-256-GCM when the feature is on, else the identity. */
fun configuredSessionValueCodec(): VerificationSessionValueCodec =
    if (FeatureManager.isFeatureEnabled(OSSVerifier2FeatureCatalog.sessionEncryptionFeature)) {
        ConfigManager.getConfig<VerificationSessionEncryptionConfig>().codec()
    } else {
        VerificationSessionValueCodec.Identity
    }
