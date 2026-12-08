package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.wallet2.persistence.encryption.WalletPersistenceException.UnsupportedDatabaseVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MobileWalletSchemaTest {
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
