package id.walt.wallet2.persistence.stores

import android.content.Context
import android.database.sqlite.SQLiteException
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File

/**
 * Android SQLDelight driver factory for app-private SQLite wallet databases.
 *
 * @param context Android context used by [AndroidSqliteDriver].
 */
public actual class DriverFactory(private val context: Context) {
    /**
     * Creates a SQLCipher-backed Android driver for [databaseName].
     *
     * @param encryptionKey Raw database key used by SQLCipher.
     * @param isDeviceLocal Stores the database under Android's no-backup directory when true.
     * @param walletId Wallet identifier used in typed persistence errors.
     */
    public actual fun createEncryptedDriver(
        databaseName: String,
        encryptionKey: DatabaseEncryptionKey,
        isDeviceLocal: Boolean,
        walletId: String,
    ): SqlDriver {
        val driver = runCatching {
            System.loadLibrary("sqlcipher")
            AndroidSqliteDriver(
                schema = WalletPersistenceDatabase.Schema,
                context = context,
                name = "$databaseName.db",
                factory = SupportSQLiteOpenHelper.Factory { configuration ->
                    val callback = configuration.callback
                    // Keep the established name, schema callbacks and journal mode. SQLCipher's default
                    // corruption handler can unlink the original file before a caller can recover it.
                    object : SQLiteOpenHelper(configuration.context, configuration.name, encryptionKey.material,
                        null, callback.version, 0, DatabaseErrorHandler { _, cause -> throw cause }, null, false) {
                        override fun onCreate(db: SQLiteDatabase) = callback.onCreate(db)
                        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = callback.onUpgrade(db, old, new)
                        override fun onDowngrade(db: SQLiteDatabase, old: Int, new: Int) = callback.onDowngrade(db, old, new)
                        override fun onConfigure(db: SQLiteDatabase) = callback.onConfigure(db)
                        override fun onOpen(db: SQLiteDatabase) = callback.onOpen(db)
                    }
                },
                useNoBackupDirectory = isDeviceLocal,
            )
        }.getOrElse { cause ->
            throw WalletPersistenceException.EncryptionConfigurationFailed(walletId, cause)
        }

        return runCatching {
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
            throw WalletPersistenceException.DatabaseUnlockFailed(walletId, cause)
        }
    }

    /** True if either supported location already contains this wallet's file. */
    public fun databaseExists(databaseName: String): Boolean = maintenanceLocations(databaseName).values.any(File::exists)

    /** Storage location of the already opened managed wallet. Ambiguous installations cannot enroll. */
    public fun existingLocation(databaseName: String): String? =
        maintenanceLocations(databaseName).filterValues(File::isFile).keys.singleOrNull()

    /** Opens only the recorded location at the current schema without creation, migration or repair. */
    public fun openExistingEncryptedDriver(
        databaseName: String, location: String, encryptionKey: DatabaseEncryptionKey, walletId: String,
    ): SqlDriver? {
        val file = maintenanceLocations(databaseName)[location]?.takeIf(File::isFile) ?: return null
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
    public actual fun deleteDatabase(databaseName: String) {
        val fileName = "$databaseName.db"
        context.deleteDatabase(fileName)
        deleteDatabaseFiles(context.getDatabasePath(fileName))
        deleteDatabaseFiles(File(context.noBackupFilesDir, fileName))
    }

    private fun maintenanceLocations(databaseName: String): Map<String, File> {
        require(databaseName.none { it == '/' || it == '\\' || it == '\u0000' })
        return mapOf(
            "database" to context.dataDir.resolve("databases/$databaseName.db"),
            "no-backup" to context.dataDir.resolve("no_backup/$databaseName.db"),
        )
    }

    private fun deleteDatabaseFiles(databaseFile: File) {
        val sidecars = listOf("", "-journal", "-shm", "-wal").map { File(databaseFile.path + it) }
        val journals = databaseFile.parentFile?.listFiles { file -> file.name.startsWith("${databaseFile.name}-mj") }.orEmpty()
        for (file in sidecars + journals) {
            check(!file.exists() || file.delete()) { "Wallet database erasure could not be completed" }
        }
    }
}
