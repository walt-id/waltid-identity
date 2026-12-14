package id.walt.wallet2.mobile.persistence

import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider

/**
 * Selects the database key source and optional app-owned credential and DID stores.
 * Even with both overrides, the SDK opens its encrypted database for signing identity,
 * keys and pending issuance. Changing stores does not migrate existing records.
 *
 * Each open calls each configured factory once with the selected wallet ID. Return a
 * view of that wallet alone, including for indexes, status updates, lists and deletion.
 * The SDK cannot detect two adapters over an unfiltered table. It can erase every
 * entry a view lists. Keep the same partition across restarts and make the view safe
 * for concurrent calls. The app owns its lifetime. Deleting local data after close
 * still uses the original view.
 *
 * @constructor Select a key owner and optional stores. Each [WalletPersistence] factory must expose
 * only the requested wallet. Deletion can remove every listed record, even after close.
 */
public data class WalletPersistence(
    /** Owner of the key for the wallet's encrypted database, even with two custom stores. */
    public val databaseKeySource: DatabaseKeySource = DatabaseKeySource.Managed,
    /**
     * Return only this wallet's credentials. Deletion can remove every listed entry, even after close.
     * See [WalletPersistence] for view ownership. Omit to use the encrypted wallet database.
     */
    public val credentialStore: ((walletId: String) -> WalletCredentialStore)? = null,
    /**
     * Return only this wallet's DIDs. Deletion can remove every listed entry, even after close.
     * See [WalletPersistence] for view ownership. Automatic selection uses the active identity's DID only when enabled.
     */
    public val didStore: ((walletId: String) -> WalletDidStore)? = null,
)

/**
 * Selects who owns the encrypted wallet database key.
 */
public sealed interface DatabaseKeySource {
    /**
     * The SDK creates one platform-protected key per database and deletes it with the wallet.
     * If the database exists and its key is unavailable, opening fails without replacing the key.
     * On Android, use one process. The database lives in the no-backup directory. Exclude
     * `walt_wallet_database_keys.xml` from preference backup and device transfer. Its wrapping
     * key stays in Android Keystore. On iOS, keep the same container and Keychain entitlements.
     */
    public data object Managed : DatabaseKeySource

    /**
     * Uses key material supplied by application code. Keep release keys separate from any preview
     * keys. Scope them to the supplied database name and wallet ID. The Android database lives in the normal
     * databases directory. Configure backup and transfer rules for the database, sidecars and
     * any app-owned key storage. Restoring the database alone cannot restore device-bound keys.
     *
     * @constructor Supply the same provider on each open and when erasing this wallet.
     */
    public data class Provided(
        /** Resolves the SQLCipher key for this wallet's database. */
        public val provider: DatabaseEncryptionKeyProvider,
    ) : DatabaseKeySource
}
