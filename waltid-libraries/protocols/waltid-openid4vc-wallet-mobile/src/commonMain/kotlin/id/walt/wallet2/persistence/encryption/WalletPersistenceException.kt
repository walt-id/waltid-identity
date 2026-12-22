package id.walt.wallet2.persistence.encryption

/**
 * The wallet could not open or manage its encrypted storage.
 */
public sealed class WalletPersistenceException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {

    /**
     * The SDK recognized an unsupported database layout. Keep the original installation and
     * its data. Open a fresh wallet with a different ID.
     *
     * @constructor Identify the version the wallet refused to migrate.
     */
    public class UnsupportedDatabaseVersion(
        /** Schema version read from the encrypted database. */
        public val version: Long,
    ) : WalletPersistenceException("Unsupported wallet database version $version")

    /**
     * The encrypted wallet database or stored database key could not be unlocked.
     *
     * @constructor Identify the affected wallet and retain the platform failure when available.
     */
    public class DatabaseUnlockFailed(walletId: String, cause: Throwable? = null) :
        WalletPersistenceException("Wallet '$walletId' database could not be unlocked", cause)

    /**
     * Encrypted persistence is unavailable or incorrectly linked/configured on this platform.
     *
     * @constructor Identify the affected wallet and retain the configuration failure when available.
     */
    public class EncryptionConfigurationFailed(walletId: String, cause: Throwable? = null) :
        WalletPersistenceException("Wallet '$walletId' encrypted persistence is not configured correctly", cause)

    /**
     * The database or a saved key record needs managed key material that is missing.
     *
     * @constructor Identify the wallet whose stored data needs its original key.
     */
    public class DatabaseKeyMissing(walletId: String) :
        WalletPersistenceException("Wallet '$walletId' is missing managed key material for existing wallet data")
}
