package id.walt.wallet2.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList

/**
 * Storage contract for credentials held by a wallet.
 * Uses [kotlinx.coroutines.flow.Flow] for listing to support large credential stores efficiently.
 */
interface WalletCredentialStore {

    suspend fun getCredential(id: String): StoredCredential?

    suspend fun listCredentials(): Flow<StoredCredential>

    /**
     * Reads up to [limit] credentials in unsigned UTF-8 identifier order, after the exclusive cursor.
     * Indexed stores override this method. Older individual adapters can stream into a bounded buffer.
     */
    suspend fun credentialsPage(afterId: String?, limit: Int): List<StoredCredential> {
        require(limit in 1..512)
        val cursor = afterId?.encodeToByteArray()?.toHexString()
        val page = mutableListOf<Pair<String, StoredCredential>>()
        listCredentials().collect { credential ->
            val key = credential.id.encodeToByteArray().toHexString()
            if (cursor == null || key > cursor) {
                val index = page.binarySearchBy(key) { it.first }
                val insertion = -index - 1
                if (index < 0 && insertion < limit) {
                    page.add(insertion, key to credential)
                    if (page.size > limit) page.removeAt(limit)
                }
            }
        }
        return page.map { it.second }
    }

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
