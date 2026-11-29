package id.walt.wallet2.mobile.persistence

import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider

/** Selects the owner of a wallet's durable state. */
public sealed interface WalletPersistence {
    /** Built-in SQLCipher with optional, independently owned credential and DID stores. */
    public data class BuiltIn(
        public val databaseKeySource: DatabaseKeySource = DatabaseKeySource.Managed,
        public val credentialStore: WalletCredentialStore? = null,
        public val didStore: WalletDidStore? = null,
    ) : WalletPersistence

    /** Every durable SDK record belongs to this host store. Signing keys retain their provider. */
    public class HostManaged internal constructor(public val store: HostWalletStore) : WalletPersistence

    public companion object {
        /** Standard SDK defaults and per-store overrides. */
        public operator fun invoke(
            databaseKeySource: DatabaseKeySource = DatabaseKeySource.Managed,
            credentialStore: WalletCredentialStore? = null,
            didStore: WalletDidStore? = null,
        ): BuiltIn = BuiltIn(databaseKeySource, credentialStore, didStore)

        /** Use the application's protected, transactional store without opening a wallet database. */
        public fun hostManaged(store: HostWalletStore): HostManaged = HostManaged(store)
    }
}

/**
 * Selects who owns the encrypted wallet database key.
 */
public sealed interface DatabaseKeySource {
    /**
     * Uses platform-protected storage to create, load, and delete the database key.
     */
    public data object Managed : DatabaseKeySource

    /**
     * Uses key material supplied by application code.
     *
     * @property provider Provider that returns SQLCipher key material for this wallet database.
     */
    public data class Provided(
        public val provider: DatabaseEncryptionKeyProvider,
    ) : DatabaseKeySource
}
