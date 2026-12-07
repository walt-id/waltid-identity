package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.db.SqlDriver
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import kotlin.test.assertFailsWith

/** Recreate the populated preview layout that preceded the inventory migration. */
internal fun checkPreviewIsRefused(open: () -> SqlDriver) {
    val driver = open()
    try {
        WalletPersistenceDatabase(driver).walletPersistenceQueries.insertDid("did:example:keep", "{}")
        for (operation in listOf("insert", "update", "delete")) {
            driver.execute(null, "DROP TRIGGER invalidate_inventory_on_$operation", 0)
        }
        driver.execute(null, "DROP TABLE credential_inventory", 0)
        driver.execute(null, "PRAGMA user_version = 4", 0)
    } finally {
        driver.close()
    }
    assertFailsWith<WalletPersistenceException.UnsupportedDatabaseVersion> { open().close() }
}
