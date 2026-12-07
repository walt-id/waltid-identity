package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.JournalMode
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.IosDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.ENOENT
import platform.posix.errno
import platform.posix.unlink
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask

/**
 * iOS SQLDelight driver factory for native SQLite wallet databases.
 */
internal class DriverFactory(internal val appGroupIdentifier: String? = null) {
    init {
        require(appGroupIdentifier == null || appGroupIdentifier.isNotBlank()) { "App Group identifier must not be blank" }
    }

    /** Uses this database container for foreground key provisioning and existing-only maintenance. */
    public fun managedKeyProvider(accessGroup: String? = null): IosDatabaseEncryptionKeyProvider =
        IosDatabaseEncryptionKeyProvider(this, accessGroup)

    /**
     * Creates a SQLCipher-backed native driver for [databaseName].
     *
     * The connection uses SQLite's rollback journal. The native driver would otherwise
     * enable WAL, which locks the `-shm` file until every connection closes. iOS then
     * terminates the suspended app with `0xdead10cc` so the Identity Document extension
     * cannot deadlock on that shared App Group file.
     *
     * @param encryptionKey Raw database key used by SQLCipher.
     * @param isDeviceLocal Reserved for platform parity; iOS database-key locality is controlled by Keychain attributes.
     * @param walletId Wallet identifier used in typed persistence errors.
     */
    fun createEncryptedDriver(
        databaseName: String,
        encryptionKey: DatabaseEncryptionKey,
        @Suppress("UNUSED_PARAMETER") isDeviceLocal: Boolean = true,
        walletId: String = databaseName,
    ): SqlDriver {
        val driver = runCatching {
            NativeSqliteDriver(
                schema = MobileWalletSchema,
                name = "$databaseName.db",
                onConfiguration = { configuration ->
                    configuration.copy(
                        journalMode = JournalMode.DELETE,
                        extendedConfig = configuration.extendedConfig.copy(basePath = sharedDatabasePath(walletId)),
                        encryptionConfig = DatabaseConfiguration.Encryption(
                            key = encryptionKey.material.toSqlCipherPassphrase(),
                        )
                    )
                },
            )
        }.getOrElse { cause ->
            if (cause is WalletPersistenceException) throw cause
            throw WalletPersistenceException.DatabaseUnlockFailed(walletId, cause)
        }

        return runCatching {
            val cipherVersion = driver.executeQuery(
                identifier = null,
                sql = "PRAGMA cipher_version;",
                mapper = { cursor ->
                    QueryResult.Value(
                        if (cursor.next().value) {
                            cursor.getString(0)
                        } else {
                            null
                        },
                    )
                },
                parameters = 0,
                binders = null,
            ).value

            if (cipherVersion.isNullOrBlank()) {
                throw WalletPersistenceException.EncryptionConfigurationFailed(walletId)
            }

            driver.executeQuery(
                identifier = null,
                sql = "SELECT count(*) FROM sqlite_master",
                mapper = { cursor ->
                    QueryResult.Value(cursor.next().value)
                },
                parameters = 0,
                binders = null,
            )
            driver
        }.getOrElse { cause ->
            driver.close()
            if (cause is WalletPersistenceException) throw cause
            throw WalletPersistenceException.DatabaseUnlockFailed(walletId, cause)
        }
    }

    /** Identifies the container used by the foreground wallet. */
    public fun existingLocation(): String = appGroupIdentifier ?: "sandbox"

    /** Opens the authorized container's existing database without creating or migrating it. */
    public fun openExistingEncryptedDriver(
        databaseName: String, location: String, encryptionKey: DatabaseEncryptionKey, walletId: String,
    ): SqlDriver? {
        if (location != existingLocation()) return null
        return ExistingSqlCipherDriver.open(databasePath(walletId, databaseName), encryptionKey.material.toSqlCipherPassphrase())
    }

    internal fun databasePath(walletId: String, databaseName: String): String {
        require(databaseName.none { it == '/' || it == '\\' || it == '\u0000' })
        val directory = sharedDatabasePath(walletId) ?: run {
            // Match SQLiter's default path without its create-directory side effect.
            val support = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
                .firstOrNull() as? String ?: throw WalletPersistenceException.EncryptionConfigurationFailed(walletId)
            "$support/databases"
        }
        return "$directory/$databaseName.db"
    }

    /**
     * Deletes the native database file and SQLite sidecar files for [databaseName].
     */
    @OptIn(ExperimentalForeignApi::class)
    fun deleteDatabase(databaseName: String) {
        val path = databasePath(databaseName.removePrefix("wallet_"), databaseName)
        for (suffix in listOf("-journal", "-shm", "-wal", "")) {
            check(unlink(path + suffix) == 0 || errno == ENOENT) { "Wallet database erasure could not be completed" }
        }
    }

    private fun ByteArray.toSqlCipherPassphrase(): String =
        joinToString(separator = "") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }

    private fun sharedDatabasePath(walletId: String): String? = runCatching { appGroupContainerPath() }
        .getOrElse { cause -> throw WalletPersistenceException.EncryptionConfigurationFailed(walletId, cause) }

    /** Returns the App Group container path, or null when this wallet is not shared with an extension. */
    private fun appGroupContainerPath(): String? = appGroupIdentifier?.let { identifier ->
        NSFileManager.defaultManager
            .containerURLForSecurityApplicationGroupIdentifier(identifier)
            ?.path
            ?: throw IllegalStateException("App Group container is unavailable: $identifier")
    }

}
