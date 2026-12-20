package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.WalletPersistenceException

// Preview databases reused schema numbers. SQLite's application_id distinguishes the public
// format even when SQLDelight skips migration because the versions match.
internal object MobileWalletSchema : SqlSchema<QueryResult.Value<Unit>> by WalletPersistenceDatabase.Schema {
    private const val APPLICATION_ID = 0x57414C33L // WAL3: optional holder DID. Alpha01 used WALT with a required DID.

    fun requireSupported(driver: SqlDriver): Long {
        val stored = driver.number("PRAGMA user_version")
        if (stored !in 1..version || driver.number("PRAGMA application_id") != APPLICATION_ID) {
            throw WalletPersistenceException.UnsupportedDatabaseVersion(stored)
        }
        return stored
    }

    override fun create(driver: SqlDriver): QueryResult.Value<Unit> {
        // Both platforms call create for version zero, even on a populated database.
        if (driver.number("SELECT count(*) FROM sqlite_master") != 0L) {
            throw WalletPersistenceException.UnsupportedDatabaseVersion(0)
        }
        WalletPersistenceDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA application_id = $APPLICATION_ID", 0)
        return QueryResult.Value(Unit)
    }

    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: AfterVersion,
    ): QueryResult.Value<Unit> {
        requireSupported(driver)
        return WalletPersistenceDatabase.Schema.migrate(driver, oldVersion, newVersion, *callbacks)
    }

    private fun SqlDriver.number(sql: String): Long = executeQuery(null, sql, { cursor ->
        check(cursor.next().value)
        QueryResult.Value(checkNotNull(cursor.getLong(0)))
    }, 0).value
}
