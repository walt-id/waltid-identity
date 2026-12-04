package id.walt.wallet2.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.toList

/**
 * Storage contract for DIDs held by a wallet.
 */
interface WalletDidStore {

    suspend fun getDid(did: String): WalletDidEntry?

    suspend fun listDids(): Flow<WalletDidEntry>

    suspend fun addDid(entry: WalletDidEntry)

    /** Returns true if the DID existed and was removed. */
    suspend fun removeDid(did: String): Boolean

    suspend fun getDefaultDid(): String? =
        listDids().firstOrNull()?.did

    /**
     * Convenience: list all DIDs as a plain list (collects the Flow).
     * Prefer [listDids] for streaming access.
     */
    suspend fun listDidsAsList(): List<WalletDidEntry> =
        listDids().toList()
}

/**
 * Prefer direct holder keys. A caller may always select a DID explicitly. Supplying [activeDid]
 * also opts into automatic selection of the active DID and locally registered credential DIDs.
 */
class OptInHolderDidStore(
    store: WalletDidStore,
    private val activeDid: (suspend () -> String?)? = null,
) : WalletDidStore by store {
    override suspend fun getDefaultDid(): String? = activeDid?.invoke()

    internal suspend fun presentationDid(subject: String?, bound: Boolean): String? {
        if (activeDid == null) return null
        if (bound && subject != null && getDid(subject) != null) return subject
        return activeDid()
    }
}

internal val Wallet.holderDidPolicy: OptInHolderDidStore?
    get() = didStore as? OptInHolderDidStore
