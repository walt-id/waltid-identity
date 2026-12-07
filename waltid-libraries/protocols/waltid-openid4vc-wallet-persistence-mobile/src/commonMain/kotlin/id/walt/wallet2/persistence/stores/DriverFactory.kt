package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey

/**
 * Platform factory for encrypted SQLDelight drivers used by the mobile wallet database.
 */
public expect class DriverFactory {
    /**
     * Creates an encrypted SQLDelight driver for the named wallet database.
     *
     * @param databaseName Base database name. Platform implementations add the expected file extension.
     * @param encryptionKey Raw database key used by SQLCipher.
     * @param isDeviceLocal Whether SDK-managed persistence should use device-local backup semantics.
     * @param walletId Wallet identifier used in typed persistence errors.
     */
    public fun createEncryptedDriver(
        databaseName: String,
        encryptionKey: DatabaseEncryptionKey,
        isDeviceLocal: Boolean = true,
        walletId: String = databaseName,
    ): SqlDriver

    /**
     * Deletes the database file and SQLite sidecar files for [databaseName].
     */
    public fun deleteDatabase(databaseName: String)
}

internal class RequiredHolderDidDatabaseException : IllegalStateException(
    "This wallet database predates optional holder DIDs. Open a fresh wallet with a different wallet ID."
)

internal fun SqlDriver.requireOptionalHolderDid() {
    val optionalDid = executeQuery(
        identifier = null,
        sql = """SELECT 1 FROM pragma_table_info('wallet_active_identity') WHERE name = 'did' AND "notnull" = 0""",
        mapper = { QueryResult.Value(it.next().value) },
        parameters = 0,
    ).value
    if (!optionalDid) throw RequiredHolderDidDatabaseException()
}

internal object EncryptedWalletSchema : SqlSchema<QueryResult.Value<Unit>> by WalletPersistenceDatabase.Schema {
    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: AfterVersion,
    ): QueryResult.Value<Unit> {
        // Refuse the required-DID layout before an upgrade can change the database.
        driver.requireOptionalHolderDid()
        return WalletPersistenceDatabase.Schema.migrate(driver, oldVersion, newVersion, *callbacks)
    }
}
