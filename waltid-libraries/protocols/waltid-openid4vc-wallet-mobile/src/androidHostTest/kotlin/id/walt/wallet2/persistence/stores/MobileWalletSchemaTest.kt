package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.wallet2.persistence.encryption.WalletPersistenceException.UnsupportedDatabaseVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MobileWalletSchemaTest {
    @Test
    fun refusesAlpha01BeforeAnyWriteEvenAtTheSameSchemaVersion() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            driver.execute(null, "PRAGMA application_id = 0x57414C54", 0)
            driver.execute(null, "PRAGMA user_version = 1", 0)
            driver.execute(null, """CREATE TABLE wallet_active_identity (
                wallet_id TEXT NOT NULL PRIMARY KEY, identity_id TEXT NOT NULL, key_id TEXT NOT NULL, did TEXT NOT NULL
            )""", 0)
            driver.execute(null, "INSERT INTO wallet_active_identity VALUES ('a','old','key-a','did:key:z123')", 0)
            driver.execute(null, "PRAGMA query_only = ON", 0)
            assertEquals(1L, assertFailsWith<UnsupportedDatabaseVersion> {
                MobileWalletSchema.requireSupported(driver)
            }.version)
            assertFailsWith<UnsupportedDatabaseVersion> { MobileWalletSchema.migrate(driver, 1, 2) }
        }
    }

    @Test
    fun schemaCallbacksRefuseUnmarkedDataBeforeWriting() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            driver.execute(null, "CREATE TABLE preview (value TEXT)", 0)
            driver.execute(null, "PRAGMA query_only = ON", 0)
            assertEquals(0L, assertFailsWith<UnsupportedDatabaseVersion> {
                MobileWalletSchema.create(driver)
            }.version)
            driver.execute(null, "PRAGMA query_only = OFF", 0)
            driver.execute(null, "PRAGMA user_version = 1", 0)
            driver.execute(null, "PRAGMA query_only = ON", 0)
            assertEquals(1L, assertFailsWith<UnsupportedDatabaseVersion> {
                MobileWalletSchema.migrate(driver, 1, 2)
            }.version)
        }
    }
}
