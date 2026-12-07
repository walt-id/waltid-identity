package id.walt.crypto2.keys

import id.walt.crypto2.algorithms.AsymmetricEncryptionAlgorithm
import id.walt.crypto2.algorithms.DigestValue
import id.walt.crypto2.algorithms.KeyAgreementAlgorithm
import id.walt.crypto2.algorithms.KeyWrappingAlgorithm
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.serialization.BinaryData
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * A key handle with an identifier, specification, intended uses and operations. Deserialized handles may require
 * `CryptoRuntime.restore` before use.
 */
@Serializable(with = KeySerializer::class)
interface Key {
    /** Key identifier in the owning store or provider. Keep the store context when resolving it. */
    val id: KeyId
    /** Key family and its parameters. */
    val spec: KeySpec
    /** Intended uses recorded for the key. Check capabilities for callable operations. */
    val usages: Set<KeyUsage>
    /**
     * Operations exposed on this handle. The default discovers implemented interfaces. Providers can supply
     * algorithm checks.
     */
    val capabilities: KeyCapabilities
        get() = KeyCapabilities(
            signer = this as? Signer,
            digestSigner = this as? DigestSigner,
            verifier = this as? Verifier,
            encryptor = this as? Encryptor,
            decryptor = this as? Decryptor,
            keyAgreement = this as? KeyAgreement,
            keyWrapper = this as? KeyWrapper,
            keyUnwrapper = this as? KeyUnwrapper,
            deleter = this as? KeyDeleter,
            publicKeyExporter = this as? PublicKeyExporter,
            privateKeyExporter = this as? PrivateKeyExporter,
        )
}

/** A handle with a descriptor that can be persisted and restored by a compatible runtime. */
interface StorableKey : Key {
    /** Descriptor for restoration. Protect it as secret because software descriptors can contain private bytes. */
    val storedKey: StoredKey
}

/** Signs complete messages with this key. A protected provider may require user authorization. */
fun interface Signer {
    /**
     * Signs the original bytes and returns the signature in the format selected by the algorithm. Unsupported
     * parameters or denied key use can throw.
     */
    suspend fun sign(data: ByteArray, algorithm: SignatureAlgorithm): ByteArray
}

/** Signs a digest calculated by the caller. */
fun interface DigestSigner {
    /**
     * Signs the supplied hash without hashing it again. Match its algorithm to the signature scheme. Incompatible
     * digests or unsupported parameters can fail.
     */
    suspend fun signDigest(digest: DigestValue, algorithm: SignatureAlgorithm): ByteArray
}

/** Checks signatures against a key. Callers establish trust in the key separately. */
fun interface Verifier {
    /**
     * Checks the original message against the signature in the algorithm’s encoding. For ECDSA, match IEEE P1363 or
     * DER to the sender. False means verification failed. Malformed input or an unsupported scheme can also throw.
     */
    suspend fun verify(data: ByteArray, signature: ByteArray, algorithm: SignatureAlgorithm): Boolean
}

/** Encrypts for a recipient under a supported public-key scheme. */
fun interface Encryptor {
    /**
     * Returns ciphertext for the plaintext bytes. Supply associated data only when the scheme and provider support
     * it. The recipient needs the same associated data, or null when absent.
     */
    suspend fun encrypt(
        plaintext: ByteArray,
        algorithm: AsymmetricEncryptionAlgorithm,
        associatedData: ByteArray?,
    ): AsymmetricCiphertext
}

/** Decrypts with the recipient key. A protected provider may prompt for authorization. */
fun interface Decryptor {
    /**
     * Returns plaintext for the supplied ciphertext. Repeat the sender’s associated data exactly, or pass null when
     * absent. Key, algorithm or authentication errors can throw.
     */
    suspend fun decrypt(
        ciphertext: AsymmetricCiphertext,
        associatedData: ByteArray?,
    ): ByteArray
}

/** Derives shared secret material using a local key and a peer key. */
fun interface KeyAgreement {
    /**
     * Combine the peer’s public key with this key using a compatible agreement scheme. Authenticate the peer
     * separately and apply the protocol’s key derivation to the returned secret.
     */
    suspend fun generateSharedSecret(
        peerPublicKey: EncodedKey,
        algorithm: KeyAgreementAlgorithm,
    ): BinaryData
}

/** Protects another key for storage or transfer. */
fun interface KeyWrapper {
    /** Wraps the supplied encoded key with this key. Preserve the returned wrapping parameters for the recipient. */
    suspend fun wrapKey(key: EncodedKeyMaterial, algorithm: KeyWrappingAlgorithm): WrappedKey
}

/** Recovers protected key material. */
fun interface KeyUnwrapper {
    /**
     * Uses the recorded wrapping scheme to recover sensitive key bytes and their encoding. Mismatched keys or
     * unsupported parameters can throw.
     */
    suspend fun unwrapKey(wrappedKey: WrappedKey): EncodedKeyMaterial
}

/** Requests deletion in the provider that owns the key. */
fun interface KeyDeleter {
    /**
     * Asks the provider to delete the key. Inspect the result for delayed deletion. Other copies and wallet records
     * require separate cleanup.
     */
    suspend fun delete(): KeyDeletionResult
}

/** Exports public key material in an encoding the provider supports. */
fun interface PublicKeyExporter {
    /** Returns public material in the provider’s default encoding. Key access or export policy can prevent export. */
    suspend fun exportPublicKey(): EncodedKey

    /**
     * Requests public material in the specified encoding. The default accepts only the provider’s default format and
     * throws if it differs.
     */
    suspend fun exportPublicKey(format: KeyEncodingFormat): EncodedKey = exportPublicKey().also {
        require(it.encodingFormat == format) { "Public key export format is not supported: $format" }
    }
}

/** Exports sensitive private key material in an encoding the provider supports. */
fun interface PrivateKeyExporter {
    /**
     * Returns sensitive private material in the provider’s default encoding. Key access or export policy can prevent
     * export.
     */
    suspend fun exportPrivateKey(): EncodedKey

    /**
     * Requests sensitive private material in the specified encoding. The default accepts only the provider’s default
     * format and throws if it differs.
     */
    suspend fun exportPrivateKey(format: KeyEncodingFormat): EncodedKey = exportPrivateKey().also {
        require(it.encodingFormat == format) { "Private key export format is not supported: $format" }
    }
}

/** Key supporting message signing. */
interface SigningKey : Key, Signer

/** Key supporting signing precomputed digests. */
interface DigestSigningKey : Key, DigestSigner

/** Key supporting signature verification. */
interface VerificationKey : Key, Verifier

/** Key supporting encryption for this recipient. */
interface EncryptingKey : Key, Encryptor {
    /** Encrypts without associated data. */
    suspend fun encrypt(plaintext: ByteArray, algorithm: AsymmetricEncryptionAlgorithm): AsymmetricCiphertext =
        encrypt(plaintext, algorithm, null)

    /**
     * Encrypts with optional associated data. The peer must supply the same bytes. Unsupported combinations can
     * throw.
     */
    override suspend fun encrypt(
        plaintext: ByteArray,
        algorithm: AsymmetricEncryptionAlgorithm,
        associatedData: ByteArray?,
    ): AsymmetricCiphertext
}

/** Key supporting decryption by this recipient. */
interface DecryptingKey : Key, Decryptor {
    /** Decrypts a message sent without associated data. */
    suspend fun decrypt(ciphertext: AsymmetricCiphertext): ByteArray = decrypt(ciphertext, null)

    /** Decrypts using the sender’s associated data, or null when absent. Authentication or key access can fail. */
    override suspend fun decrypt(
        ciphertext: AsymmetricCiphertext,
        associatedData: ByteArray?,
    ): ByteArray
}

/** Key supporting agreement with a peer. */
interface KeyAgreementKey : Key, KeyAgreement

/** Key supporting wrapping key material. */
interface KeyWrappingKey : Key, KeyWrapper

/** Key supporting unwrapping key material. */
interface KeyUnwrappingKey : Key, KeyUnwrapper

/**
 * Operations and algorithms exposed by one handle. A positive algorithm check alone cannot grant key usage or
 * user authorization.
 *
 * @constructor Supply supported operations and algorithm sets. Omitted operations are unavailable. Override a
 * predicate when support depends on parameters.
 */
data class KeyCapabilities(
    /** Signs original message bytes. Null when unavailable. */
    val signer: Signer? = null,
    /** Signs a precomputed digest. Null when unavailable. */
    val digestSigner: DigestSigner? = null,
    /** Verifies a message signature. Null when unavailable. */
    val verifier: Verifier? = null,
    /** Encrypts for the recipient. Null when unavailable. */
    val encryptor: Encryptor? = null,
    /** Recovers plaintext with this key. Null when unavailable. */
    val decryptor: Decryptor? = null,
    /** Combines this key with a peer public key. Null when unavailable. */
    val keyAgreement: KeyAgreement? = null,
    /** Protects other key material. Null when unavailable. */
    val keyWrapper: KeyWrapper? = null,
    /** Recovers wrapped key material. Null when unavailable. */
    val keyUnwrapper: KeyUnwrapper? = null,
    /** Asks the provider to delete this key. Null when unavailable. */
    val deleter: KeyDeleter? = null,
    /** Exports the public part in a supported format. Null when unavailable. */
    val publicKeyExporter: PublicKeyExporter? = null,
    /** Exports sensitive private material. Managed keys often prohibit this. Null when unavailable. */
    val privateKeyExporter: PrivateKeyExporter? = null,
    /** Advertised signature schemes. A custom support check can recognize additional parameter combinations. */
    val signatureAlgorithms: Set<SignatureAlgorithm> = emptySet(),
    /** Advertised encryption schemes. A custom support check can recognize additional parameter combinations. */
    val encryptionAlgorithms: Set<AsymmetricEncryptionAlgorithm> = emptySet(),
    /** Advertised key wrapping schemes. A custom support check can recognize additional parameter combinations. */
    val keyWrappingAlgorithms: Set<KeyWrappingAlgorithm> = emptySet(),
    /** Advertised key agreement schemes. A custom support check can recognize additional parameter combinations. */
    val keyAgreementAlgorithms: Set<KeyAgreementAlgorithm> = emptySet(),
    /** Checks a specific signature scheme and its parameters. Defaults to membership in the advertised set. */
    val supportsSignatureAlgorithm: (SignatureAlgorithm) -> Boolean = { it in signatureAlgorithms },
    /** Checks a specific encryption scheme and its parameters. Defaults to membership in the advertised set. */
    val supportsEncryptionAlgorithm: (AsymmetricEncryptionAlgorithm) -> Boolean = { it in encryptionAlgorithms },
    /** Checks a specific key agreement scheme and its parameters. Defaults to membership in the advertised set. */
    val supportsKeyAgreementAlgorithm: (KeyAgreementAlgorithm) -> Boolean = { it in keyAgreementAlgorithms },
    /** Checks a specific key wrapping scheme and its parameters. Defaults to membership in the advertised set. */
    val supportsKeyWrappingAlgorithm: (KeyWrappingAlgorithm) -> Boolean = { it in keyWrappingAlgorithms },
)

/** Exposes the public counterpart of a key as another handle. */
interface PublicKeyAccessible : Key {
    /** Returns the public handle. Use its capabilities to discover supported operations. */
    suspend fun publicKey(): Key
}

/** Key with a public export operation. */
interface PublicKeyExportable : Key, PublicKeyExporter

/** Key whose private material can leave the provider under its export policy. */
interface PrivateKeyExportable : Key, PrivateKeyExporter

/**
 * A software-key view. Deserialization returns a non-operational handle; call
 * [id.walt.crypto2.CryptoRuntime.restore] before using cryptographic capabilities.
 */
@Serializable(with = SoftwareKeySerializer::class)
interface SoftwareKey : StorableKey {
    /** Restoration data that may contain the private key. Store it encrypted. */
    override val storedKey: StoredKey.Software
    /** Identifier recorded in the descriptor. */
    override val id: KeyId get() = storedKey.id
    /** Key specification recorded in the descriptor. */
    override val spec: KeySpec get() = storedKey.spec
    /** Intended uses recorded in the descriptor. */
    override val usages: Set<KeyUsage> get() = storedKey.usages
}

/** Key supporting verification with a software public key. */
interface SoftwareVerificationKey : SoftwareKey, VerificationKey, PublicKeyAccessible

/** Key supporting software signing and private key export. */
interface SoftwareSigningKey : SoftwareKey, SigningKey, PublicKeyAccessible, PrivateKeyExportable {
    /** Returns the corresponding public verification handle. */
    override suspend fun publicKey(): SoftwareVerificationKey
}

/** Key supporting both signing and verification in software. */
interface SoftwareSigningAndVerificationKey : SoftwareSigningKey, SoftwareVerificationKey

/** Key supporting software encryption. */
interface SoftwareEncryptionKey : SoftwareKey, EncryptingKey

/** Key supporting software decryption and private key export. */
interface SoftwareDecryptionKey : SoftwareKey, DecryptingKey, PublicKeyAccessible, PrivateKeyExportable {
    /** Returns the public encryption handle for this recipient. */
    override suspend fun publicKey(): SoftwareEncryptionKey
}

/** Key supporting both encryption and decryption in software. */
interface SoftwareEncryptionAndDecryptionKey : SoftwareEncryptionKey, SoftwareDecryptionKey

/** Key supporting software agreement and export of the key pair. */
interface SoftwareKeyAgreementKey : SoftwareKey, KeyAgreementKey, PublicKeyExportable, PrivateKeyExportable

/**
 * A managed-key descriptor. Deserialization does not contact its provider; call
 * [id.walt.crypto2.CryptoRuntime.restore] to explicitly materialize the key.
 */
@Serializable(with = ManagedKeySerializer::class)
interface ManagedKey : StorableKey {
    /** Reference to a provider-owned key. Restoration requires access to that provider. */
    override val storedKey: StoredKey.Managed
    /** Identifier recorded in the descriptor. */
    override val id: KeyId get() = storedKey.id
    /** Key specification recorded in the descriptor. */
    override val spec: KeySpec get() = storedKey.spec
    /** Intended uses recorded in the descriptor. */
    override val usages: Set<KeyUsage> get() = storedKey.usages
}

/** Key that supports a provider deletion request. */
interface DeletableKey : Key, KeyDeleter

/** Extent of deletion reported by the key provider. */
sealed interface KeyDeletionResult {
    /** Provider reports deletion of its copy. Other copies can remain. */
    data object Deleted : KeyDeletionResult
    /**
     * Provider accepted deletion for a later time.
     *
     * @constructor Record the deletion time reported by the provider.
     */
    data class Scheduled(
        /** Scheduled deletion instant. Check the provider for eventual completion. */
        val at: Instant,
    ) : KeyDeletionResult
}
