package id.walt.wallet2.data

import id.walt.crypto.keys.Key
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.crypto2.keys.KeyUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.toList

/**
 * A provider understood the key reference but cannot grant the requested operation.
 *
 * @constructor Describe the unavailable usage without including private key material.
 */
class WalletKeyUsageUnsupportedException(message: String) : IllegalArgumentException(message)

/**
 * Storage contract for cryptographic keys held by a wallet.
 */
interface WalletKeyStore {

    /** Returns the legacy key for this ID or null if unavailable through the legacy API. Propagate provider failures. */
    suspend fun getKey(keyId: String): Key?

    /**
     * Resolves operational key material with all [usages]. Implementations report a known usage
     * rejection with [WalletKeyUsageUnsupportedException]; provider/configuration failures remain
     * distinct exceptions.
     */
    suspend fun getCrypto2Key(keyId: String, usages: Set<KeyUsage> = emptySet()): Crypto2Key? = null

    /**
     * Resolves immutable public material for identity matching without returning or authorizing an
     * operational private-key handle. Stores that cannot provide a public-only view fail closed.
     */
    suspend fun getPublicKeyMaterial(keyId: String): WalletPublicKeyMaterial? = null

    /** Looks up both key representations. The default returns null if neither exists. `usages` applies to the crypto2 lookup. */
    suspend fun getKeyMaterial(keyId: String, usages: Set<KeyUsage> = emptySet()): WalletKeyStoreEntry? {
        val crypto2Key = getCrypto2Key(keyId, usages)
        val legacyKey = getKey(keyId)
        return if (legacyKey != null || crypto2Key != null) {
            WalletKeyStoreEntry(keyId, legacyKey, crypto2Key)
        } else null
    }

    /** Streams all key metadata entries. Uses Flow for consistency with credential/DID stores. */
    suspend fun listKeys(): Flow<WalletKeyInfo>

    /**
     * Persists a key and returns its assigned ID.
     * The implementation decides the ID strategy (e.g. key thumbprint).
     */
    suspend fun addKey(key: Key): String

    /** Stores a crypto2 key and returns its local ID. The default throws [UnsupportedOperationException]. */
    suspend fun addCrypto2Key(key: Crypto2Key): String =
        throw UnsupportedOperationException("This wallet key store does not support crypto2-only keys")

    /** Removes the key with the given keyId. Returns true if it existed. */
    suspend fun removeKey(keyId: String): Boolean

    /** Returns the default legacy key. The fallback checks only the first listed ID. */
    suspend fun getDefaultKey(): Key? =
        listKeys().firstOrNull()?.let { getKey(it.keyId) }

    /** Returns a default key for all requested usages. The fallback collects the listing and takes the first non-null lookup. Provider errors propagate. */
    suspend fun getDefaultCrypto2Key(usages: Set<KeyUsage> = emptySet()): Crypto2Key? =
        listKeys().toList().firstNotNullOfOrNull { getCrypto2Key(it.keyId, usages) }

    /** Resolves this store's explicitly selected default; identity-aware stores may return null while pending. */
    suspend fun getDefaultKeyMaterial(usages: Set<KeyUsage> = emptySet()): WalletKeyStoreEntry? =
        listKeys().firstOrNull()?.let { getKeyMaterial(it.keyId, usages) }

    /** Convenience: collect all keys as a list. */
    suspend fun listKeysAsList(): List<WalletKeyInfo> =
        listKeys().toList()
}

/**
 * Public key for matching a credential without authorizing a signing or key agreement operation.
 *
 * @constructor Supply a JWK containing only public parameters. A key marked private is rejected.
 */
data class WalletPublicKeyMaterial(
    /** Public JWK used to compute the holder-key thumbprint. */
    val publicJwk: EncodedKey.Jwk,
) {
    init {
        require(!publicJwk.privateMaterial) { "Wallet public-key material must not contain private key data" }
    }
}

/**
 * Provider handles for one key. Either representation can be unavailable. Keep these handles out of logs and serialized app state.
 *
 * @constructor Group the available representations under their store ID and optional durable reference.
 */
data class WalletKeyStoreEntry(
    /** Key identifier within its provider. */
    val keyId: String,
    /** Key handle for the legacy API, if supported. */
    val legacyKey: Key?,
    /** Key handle with crypto2 usages and capabilities, if supported. */
    val crypto2Key: Crypto2Key?,
    /** Opaque resolver-owned reference when this entry came from a configured wallet key provider. */
    val keyReference: String? = null,
) {
    /** Returns the crypto2 handle or throws [IllegalArgumentException] if absent. */
    fun requireCrypto2Key(): Crypto2Key =
        requireNotNull(crypto2Key) { "Key '$keyId' is not available through crypto2" }
}
