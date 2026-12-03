package id.walt.wallet2.persistence.stores

import id.walt.crypto2.keys.StoredKey
import id.walt.wallet2.persistence.db.WalletPersistenceQueries
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.time.Clock

/** Signing keys backed by the encrypted wallet's existing descriptor and active-identity tables. */
public class SqlDelightKeyStore(
    managedKeyProvider: PlatformManagedKeyProvider,
    private val queries: WalletPersistenceQueries,
    private val identityWalletId: String = "default",
) : WalletSigningKeyStore(managedKeyProvider) {
    override suspend fun descriptor(id: String): String? = queries.selectByKeyId(id).executeAsOneOrNull()?.stored_key

    override fun descriptors(): Flow<Pair<String, String>> = flow {
        queries.selectAll().executeAsList().forEach { emit(it.key_id to it.stored_key) }
    }

    override suspend fun saveDescriptor(id: String, value: String) {
        queries.insert(id, Clock.System.now().toEpochMilliseconds(), value)
    }

    override suspend fun deleteDescriptor(id: String) { queries.deleteByKeyId(id) }

    override suspend fun activeKeyId(): String? = queries.selectActiveIdentity(identityWalletId).executeAsOneOrNull()?.key_id

    /** Reads the validated provider descriptor from the encrypted connection. */
    public fun storedKey(keyId: String): StoredKey? = queries.selectByKeyId(keyId).executeAsOneOrNull()?.let {
        decodeStoredKey(keyId, it.stored_key)
    }
}
