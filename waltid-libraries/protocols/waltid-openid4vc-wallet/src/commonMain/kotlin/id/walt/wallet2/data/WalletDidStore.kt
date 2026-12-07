package id.walt.wallet2.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.toList

/** Optional lookup for stores that can enumerate DIDs without decoding their documents. */
interface WalletDidIndex {
    /**
     * Returns each DID in this wallet view once. Include DIDs with unreadable documents so
     * wallet erasure can still remove them. Propagate read failures.
     */
    suspend fun listDidStrings(): List<String>
}

/**
 * Storage contract for DIDs held by a wallet.
 *
 * For mobile overrides, return a view scoped to the requested wallet ID.
 * The wallet can delete every DID the view lists. Make concurrent calls safe
 * and propagate storage errors instead of reporting missing or empty data. Implement
 * [WalletDidIndex] when a damaged document could otherwise prevent erasure.
 */
interface WalletDidStore {

    /** Returns the matching document in this view, or null if absent. */
    suspend fun getDid(did: String): WalletDidEntry?

    /** Emits each entry once in a stable order and completes. */
    suspend fun listDids(): Flow<WalletDidEntry>

    /** Adds or replaces the document by DID. Complete the write before returning. */
    suspend fun addDid(entry: WalletDidEntry)

    /** Returns true if the DID existed and was removed. */
    suspend fun removeDid(did: String): Boolean

    /**
     * Defaults to the first listed DID, or null for an empty view.
     * The mobile SDK uses the active signing identity to select its default DID.
     */
    suspend fun getDefaultDid(): String? =
        listDids().firstOrNull()?.did

    /**
     * Convenience: list all DIDs as a plain list (collects the Flow).
     * Prefer [listDids] for streaming access.
     */
    suspend fun listDidsAsList(): List<WalletDidEntry> =
        listDids().toList()
}
