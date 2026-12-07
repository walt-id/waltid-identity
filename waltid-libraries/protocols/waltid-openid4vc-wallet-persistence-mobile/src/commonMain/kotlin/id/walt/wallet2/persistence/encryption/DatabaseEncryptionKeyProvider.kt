package id.walt.wallet2.persistence.encryption

/**
 * Supplies and protects a key for each wallet database. Scope each provider to its storage
 * container when the same wallet ID can occur in multiple containers.
 */
public interface DatabaseEncryptionKeyProvider {

    /**
     * Returns the key for [walletId] and [databaseName]. Create a key only for a new database.
     * Persist it before returning and coordinate concurrent opens so every caller receives the same bytes.
     * If an existing key is unavailable, throw without replacing it.
     */
    public suspend fun getOrCreateKey(walletId: String, databaseName: String): DatabaseEncryptionKey

    /**
     * Deletes only this database's key. Succeed if already absent and throw if removal fails.
     */
    public suspend fun deleteKey(walletId: String, databaseName: String)
}
