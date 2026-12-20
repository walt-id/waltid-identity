package id.walt.crypto2.providers

import id.walt.crypto2.algorithms.AsymmetricEncryptionAlgorithm
import id.walt.crypto2.algorithms.KeyAgreementAlgorithm
import id.walt.crypto2.algorithms.KeyWrappingAlgorithm
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyEncodingFormat
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.ManagedKey
import id.walt.crypto2.keys.ProviderId
import id.walt.crypto2.keys.SoftwareKey
import id.walt.crypto2.keys.StoredKey
import id.walt.crypto2.serialization.BinaryData

/** Operation for which a caller is checking provider support. */
enum class CryptoOperation {
    /** Generate a new key. */
    GENERATE_KEY,
    /** Import existing key material. */
    IMPORT_KEY,
    /** Create a signature. */
    SIGN,
    /** Check a signature. */
    VERIFY,
    /** Encrypt for a recipient. */
    ENCRYPT,
    /** Recover plaintext. */
    DECRYPT,
    /** Derive a shared secret. */
    KEY_AGREEMENT,
    /** Protect another key. */
    WRAP,
    /** Recover a protected key. */
    UNWRAP,
    /** Delete a provider key. */
    DELETE,
    /** Export public key material. */
    EXPORT_PUBLIC,
    /** Export private key material. */
    EXPORT_PRIVATE,
}

/**
 * One operation for provider selection. Support can depend on the key, intended uses and exact algorithm
 * parameters.
 *
 * @constructor Supply the relevant algorithm or encoding. Omit constraints that do not apply.
 */
data class CryptoRequirement(
    /** Operation the caller needs. */
    val operation: CryptoOperation,
    /** Required key family and parameters. */
    val spec: KeySpec,
    /** Intended uses the provider should support. */
    val usages: Set<KeyUsage>,
    /** Signature scheme to check, when relevant. */
    val signatureAlgorithm: SignatureAlgorithm? = null,
    /** Encryption scheme to check, when relevant. */
    val encryptionAlgorithm: AsymmetricEncryptionAlgorithm? = null,
    /** Agreement scheme to check, when relevant. */
    val keyAgreementAlgorithm: KeyAgreementAlgorithm? = null,
    /** Wrapping scheme to check, when relevant. */
    val keyWrappingAlgorithm: KeyWrappingAlgorithm? = null,
    /** Representation needed for generation, import or export, if specified. */
    val keyEncoding: KeyEncodingFormat? = null,
)

/**
 * Request for a new software key. Its descriptor can contain secret material.
 *
 * @constructor Select the identifier, parameters, intended uses and an encoding the restore provider supports.
 */
data class GenerateSoftwareKeyRequest(
    /** Identifier to retain on the generated key. */
    val id: KeyId,
    /** Key family and parameters to generate. */
    val spec: KeySpec,
    /** Operations the generated key should permit. */
    val usages: Set<KeyUsage>,
    /** Encoding of the stored material. Defaults to JWK. */
    val keyEncoding: KeyEncodingFormat = KeyEncodingFormat.JWK,
    /** Optional metadata to retain with the key descriptor. */
    val metadata: Map<String, String> = emptyMap(),
)

/**
 * Request for a provider-managed key. Protection depends on the provider and its options.
 *
 * @constructor Supply options in the format understood by the provider.
 */
data class GenerateManagedKeyRequest(
    /** Identifier to retain on the generated key. */
    val id: KeyId,
    /** Key family and parameters to generate. */
    val spec: KeySpec,
    /** Operations the generated key should permit. */
    val usages: Set<KeyUsage>,
    /** Opaque creation settings. Empty by default. Protect any sensitive values. */
    val providerOptions: BinaryData = BinaryData(byteArrayOf()),
    /** Optional metadata to retain with the key descriptor. */
    val metadata: Map<String, String> = emptyMap(),
)

/**
 * Generates software keys and restores encoded descriptors. The runtime uses the support check to select one
 * provider.
 */
interface SoftwareKeyProvider {
    /** Stable identifier for explicit selection. Must be unique among registered software providers. */
    val id: ProviderId

    /**
     * Return whether this provider implements the requested combination. The runtime picks the first match. Later
     * generation or import failures propagate.
     */
    fun supports(requirement: CryptoRequirement): Boolean

    /**
     * Generate a new key with the requested ID, parameters and usages. Return an operational handle and retain
     * enough descriptor data for restoration.
     */
    suspend fun generate(request: GenerateSoftwareKeyRequest): SoftwareKey

    /** Restore a key from software material. Reject incompatible descriptors. Treat private material as secret. */
    suspend fun restore(stored: StoredKey.Software): SoftwareKey

    /** Release provider resources on runtime close. The default does nothing. */
    suspend fun close() = Unit
}

/**
 * Creates and reopens keys held by an external service or native store. A descriptor remains tied to its
 * original provider.
 */
interface ManagedKeyProvider {
    /** Stable identifier persisted with managed keys. Keep it unique among registered managed providers. */
    val id: ProviderId

    /**
     * Create the requested key and return a handle with restoration data. If a response is lost, check the provider
     * before retrying.
     */
    suspend fun generate(request: GenerateManagedKeyRequest): ManagedKey

    /**
     * Open the existing provider key. Validate its identity, parameters and allowed operations. Fail if it is
     * missing or inaccessible.
     */
    suspend fun restore(stored: StoredKey.Managed): ManagedKey

    /** Release connections or other resources on runtime close. The default does nothing. Key deletion is separate. */
    suspend fun close() = Unit
}

/**
 * Restricts providers for an operation. Software selection uses the first eligible match. Managed restoration
 * always needs the recorded provider.
 */
sealed interface ProviderSelection {
    /** Check software providers in registration order for support, or allow the recorded managed provider. */
    data object Automatic : ProviderSelection
    /**
     * Restrict the operation to one registered provider.
     *
     * @constructor Choose the exact provider. Selection fails if it is missing or unsuitable.
     */
    data class Only(
        /** Required provider identifier. */
        val provider: ProviderId,
    ) : ProviderSelection
    /**
     * Ordered software candidates or an allowed set for managed restoration.
     *
     * @constructor Supply a nonempty list. Software resolution skips missing and unsupported providers. Failure
     * after selection propagates.
     */
    data class FirstAvailable(
        /** Provider identifiers in preference order. */
        val providers: List<ProviderId>,
    ) : ProviderSelection {
        init {
            require(providers.isNotEmpty()) { "At least one provider must be selected" }
        }
    }
}
