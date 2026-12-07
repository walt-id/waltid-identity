package id.walt.wallet2.persistence.stores

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteOpenHelper
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import java.io.File
import java.nio.file.Files

private val schemaLock = Any()

/**
 * Android SQLDelight driver factory for app-private SQLite wallet databases.
 *
 * @param context Android context used by [AndroidSqliteDriver].
 */
internal class DriverFactory(private val context: Context) {
    /**
     * Creates a SQLCipher-backed Android driver for [databaseName].
     *
     * @param encryptionKey Raw database key used by SQLCipher.
     * @param isDeviceLocal Stores the database under Android's no-backup directory when true.
     * @param walletId Wallet identifier used in typed persistence errors.
     */
    fun createEncryptedDriver(
        databaseName: String,
        encryptionKey: DatabaseEncryptionKey,
        isDeviceLocal: Boolean = true,
        walletId: String = databaseName,
    ): SqlDriver {
        val driver = runCatching {
            System.loadLibrary("sqlcipher")
            val file = databaseFile(databaseName, isDeviceLocal)
            // Refuse to open a second wallet under the same name or adopt an older location.
            val other = databaseFile(databaseName, !isDeviceLocal)
            check(Files.notExists(other.toPath())) { "Another wallet location exists. Use a fresh wallet ID." }
            AndroidSqliteDriver(
                schema = MobileWalletSchema,
                context = context,
                // SQLCipher resolves the name itself and ignores AndroidX's no-backup flag.
                name = file.absolutePath,
                factory = SupportSQLiteOpenHelper.Factory { configuration ->
                    val callback = configuration.callback
                    // The default corruption handler can delete a file the caller needs for recovery.
                    object : SQLiteOpenHelper(configuration.context, configuration.name, encryptionKey.material,
                        null, callback.version, 0, DatabaseErrorHandler { _, cause -> throw cause }, null, false) {
                        override fun onCreate(db: SQLiteDatabase) = callback.onCreate(db)
                        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = callback.onUpgrade(db, old, new)
                        override fun onDowngrade(db: SQLiteDatabase, old: Int, new: Int) = callback.onDowngrade(db, old, new)
                        override fun onConfigure(db: SQLiteDatabase) = callback.onConfigure(db)
                        override fun onOpen(db: SQLiteDatabase) = callback.onOpen(db)
                    }
                },
            )
        }.getOrElse { cause ->
            throw WalletPersistenceException.EncryptionConfigurationFailed(walletId, cause)
        }

        return try {
            // SQLDelight opens lazily. Two helpers can both see version zero and try to create the schema.
            synchronized(schemaLock) {
                driver.executeQuery(
                    identifier = null,
                    sql = "SELECT count(*) FROM sqlite_master",
                    mapper = { cursor -> QueryResult.Value(cursor.next().value) },
                    parameters = 0,
                    binders = null,
                )
            }
            driver
        } catch (cause: Throwable) {
            driver.close()
            if (cause is WalletPersistenceException) throw cause
            throw WalletPersistenceException.DatabaseUnlockFailed(walletId, cause)
        }
    }

    /** Storage location of the already opened managed wallet. Ambiguous installations cannot enroll. */
    public fun existingLocation(databaseName: String): String? =
        context.walletDatabaseLocations(databaseName).filterValues(File::isFile).keys.singleOrNull()

    /** Opens only the recorded location at the current schema without creation, migration or repair. */
    public fun openExistingEncryptedDriver(
        databaseName: String, location: String, encryptionKey: DatabaseEncryptionKey, walletId: String,
    ): SqlDriver? {
        val file = context.walletDatabaseLocations(databaseName)[location]?.takeIf(File::isFile) ?: return null
        System.loadLibrary("sqlcipher")
        try {
            val connection = SQLiteDatabase.openDatabase(
                file.path, encryptionKey.material, null, SQLiteDatabase.OPEN_READWRITE,
                DatabaseErrorHandler { _, cause -> throw cause }, null,
            )
            try {
                if (connection.version.toLong() == WalletPersistenceDatabase.Schema.version) {
                    return AndroidSqliteDriver(connection)
                }
            } catch (failure: Throwable) {
                connection.close()
                throw failure
            }
            connection.close()
            return null
        } catch (failure: SQLiteException) {
            throw WalletPersistenceException.DatabaseUnlockFailed(walletId, failure)
        }
    }

    /**
     * Deletes the Android database file and SQLite sidecar files for [databaseName].
     */
    fun deleteDatabase(databaseName: String, isDeviceLocal: Boolean = true) {
        val file = databaseFile(databaseName, isDeviceLocal)
        for (suffix in listOf("-journal", "-shm", "-wal", "")) {
            Files.deleteIfExists(File(file.path + suffix).toPath())
        }
    }

    private fun databaseFile(name: String, deviceLocal: Boolean): File =
        if (deviceLocal) File(context.noBackupFilesDir, "$name.db") else context.getDatabasePath("$name.db")
}

internal fun Context.walletDatabaseLocations(databaseName: String): Map<String, File> {
    require(databaseName.none { it == '/' || it == '\\' || it == '\u0000' })
    return mapOf(
        "database" to dataDir.resolve("databases/$databaseName.db"),
        "no-backup" to dataDir.resolve("no_backup/$databaseName.db"),
    )
}
