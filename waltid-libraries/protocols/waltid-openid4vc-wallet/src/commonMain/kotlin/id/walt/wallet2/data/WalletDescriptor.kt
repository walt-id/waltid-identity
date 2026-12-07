package id.walt.wallet2.data

import id.walt.crypto2.keys.StoredKey
import kotlinx.serialization.Serializable

/**
 * Persistent configuration used to assemble a shared wallet from registered stores.
 * Protect the descriptor as key material when it contains static keys.
 *
 * @constructor Supply stable store IDs in lookup order. Changing the order can invalidate
 * saved holder-key references.
 */
@Serializable
data class WalletDescriptor(
    /** Stable identifier of the wallet that owns these store selections. */
    val id: String,

    /** IDs of key stores attached to this wallet (ordered; first match wins on lookup). */
    val keyStoreIds: List<String> = emptyList(),

    /** IDs of credential stores attached to this wallet (write to first, read from all). */
    val credentialStoreIds: List<String> = emptyList(),

    /** ID of the DID store attached to this wallet, or null if none. */
    val didStoreId: String? = null,

    /**
     * Serialized static key (using [id.walt.crypto.keys.KeySerialization.serializeKey])
     * for store-less / isolated-only wallets. Null if the wallet uses key stores.
     */
    val serializedStaticKey: String? = null,

    /** Static DID fallback when no DID store is configured. */
    val staticDid: String? = null,

    /**
     * ID of the preferred default key. When set, [Wallet.defaultKey] returns this key
     * instead of the first key in the stores. Null means "use first key".
     */
    val defaultKeyId: String? = null,

    /**
     * The preferred default DID. When set, [Wallet.defaultDid] returns this DID
     * instead of the first DID in the store. Null means "use first DID".
     */
    val defaultDidId: String? = null,

    /** Native crypto2 sidecar for [serializedStaticKey][WalletDescriptor.serializedStaticKey]. */
    val crypto2StaticKey: StoredKey? = null,
)
