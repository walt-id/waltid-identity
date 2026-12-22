package id.walt.wallet2.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList

/** Optional lookup for stores that can enumerate IDs without loading credentials. */
interface WalletCredentialIdIndex {
    /**
     * Returns each stored ID once, in [WalletCredentialStore.listCredentials] order. Include IDs
     * with unreadable payloads so wallet erasure can still remove them. Propagate read failures.
     */
    suspend fun orderedCredentialIds(): List<String>
}

/**
 * Storage contract for credentials held by a wallet.
 *
 * For mobile overrides, return a view scoped to the requested wallet ID. Apply that
 * scope to every operation, including optional ID, inventory and status indexes.
 * The mobile wallet can delete every entry the view lists. Make concurrent calls
 * safe and propagate storage errors instead of reporting missing or empty data.
 */
interface WalletCredentialStore {

    /** Looks up a wallet-local ID. Returns null when no entry has that ID. */
    suspend fun getCredential(id: String): StoredCredential?

    /** Emits each entry once and completes. Mobile consumers collect the whole flow and rely on stable order. */
    suspend fun listCredentials(): Flow<StoredCredential>

    /**
     * Adds or replaces one entry by ID. Complete the write before returning.
     * Preserve the signed credential, disclosures, metadata and holder binding on reload.
     */
    suspend fun addCredential(entry: StoredCredential)

    /** Returns true if the credential existed and was removed. */
    suspend fun removeCredential(id: String): Boolean

    /**
     * Convenience: list all credentials as a plain list (collects the Flow).
     * Prefer [listCredentials] for streaming access.
     */
    suspend fun listCredentialsAsList(): List<StoredCredential> =
        listCredentials().toList()
}
