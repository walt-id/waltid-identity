package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ActiveIdentityMigrationTest {
    @Test
    fun migratePreservesExistingBindingsAndAllowsKeyOnlyActivation() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            driver.execute(null, "CREATE TABLE wallet_active_identity (wallet_id TEXT NOT NULL PRIMARY KEY, identity_id TEXT NOT NULL, key_id TEXT NOT NULL, did TEXT NOT NULL)", 0)
            driver.execute(null, "CREATE TABLE wallet_identity_records (wallet_id TEXT NOT NULL PRIMARY KEY, phase TEXT NOT NULL, payload TEXT NOT NULL)", 0)
            driver.execute(null, "INSERT INTO wallet_active_identity VALUES ('wallet', 'original', 'key', 'did:key:ExactCase')", 0)
            WalletPersistenceDatabase.Schema.migrate(driver, 4, 5)
            val queries = WalletPersistenceDatabase(driver).walletPersistenceQueries
            queries.putIdentityRecord("wallet", "Active", "{}")
            val original = queries.selectActiveIdentity("wallet").executeAsOne()
            assertEquals("original", original.identity_id)
            assertEquals("key", original.key_id)
            assertEquals("did:key:ExactCase", original.did)
            queries.putIdentityRecord("second", "Active", "{}")
            queries.setActiveIdentity("second", "new", "other", null)
            assertNull(queries.selectActiveIdentity("second").executeAsOne().did)
        } finally {
            driver.close()
        }
    }
}
