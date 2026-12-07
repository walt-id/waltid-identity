package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.WalletPersistenceException

// Earlier preview builds reused a version number for incompatible layouts. Running their
// generated migration can mark an incomplete database current. Reject before the first write.
internal object MobileWalletSchema : SqlSchema<QueryResult.Value<Unit>> by WalletPersistenceDatabase.Schema {
    private const val FIRST_PUBLIC_VERSION = 5L

    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: AfterVersion,
    ): QueryResult.Value<Unit> {
        if (oldVersion !in FIRST_PUBLIC_VERSION..newVersion) {
            throw WalletPersistenceException.UnsupportedDatabaseVersion(oldVersion)
        }
        return WalletPersistenceDatabase.Schema.migrate(driver, oldVersion, newVersion, *callbacks)
    }
}
