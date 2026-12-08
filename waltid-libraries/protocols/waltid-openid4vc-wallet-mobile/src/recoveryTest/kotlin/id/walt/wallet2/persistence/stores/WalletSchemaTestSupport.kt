package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.use
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

// Include a preview with the same version as the release, unversioned data and a future release.
internal val unsupportedVersions = listOf(0L, 1L, 4L, 5L, 6L, 7L, MobileWalletSchema.version + 100)

internal suspend fun <T : Any> checkForeignSchemaIsRefused(
    id: String,
    version: Long,
    key: DatabaseEncryptionKey,
    open: suspend (WalletConfiguration) -> Wallet,
    driver: () -> SqlDriver,
    maintenance: () -> SqlDriver?,
    snapshot: () -> T,
) {
    var deleted = false
    val provider = object : DatabaseEncryptionKeyProvider {
        override suspend fun getOrCreateKey(walletId: String, databaseName: String) = key
        override suspend fun deleteKey(walletId: String, databaseName: String) { deleted = true }
    }
    val config = WalletConfiguration(walletId = id,
        persistence = WalletPersistence(databaseKeySource = DatabaseKeySource.Provided(provider)))
    val closed = open(config)
    closed.close()
    driver().use {
        WalletPersistenceDatabase(it).walletPersistenceQueries.insertDid("did:example:keep", "{}")
        if (version <= 7) it.execute(null, "PRAGMA application_id = 0", 0)
        it.execute(null, "PRAGMA user_version = $version", 0)
    }
    val original = snapshot()
    fun checkFailure(failure: WalletPersistenceException) {
        // SQLiter refuses a downgrade before invoking the schema callback.
        if (version > MobileWalletSchema.version && failure is WalletPersistenceException.DatabaseUnlockFailed) {
            assertIs<IllegalStateException>(failure.cause)
        } else {
            assertEquals(version, assertIs<WalletPersistenceException.UnsupportedDatabaseVersion>(failure).version)
        }
    }
    checkFailure(assertFailsWith { open(config).close() })
    maintenance().use { assertNull(it) }
    checkFailure(assertFailsWith { closed.deleteLocalData() })
    assertFalse(deleted)
    assertEquals(original, snapshot())
}

// Copy a spilled, uncommitted transaction to a new path. The copy has the same hot journal
// as an interrupted process, with no live writer lock and no need to kill the test runner.
internal fun checkInterruptedWriteRecovery(
    open: (String) -> SqlDriver,
    maintenance: (String) -> SqlDriver?,
    copyDatabaseAndJournal: (String, String) -> ByteArray,
    delete: (String) -> Unit,
) {
    val source = "source-${Uuid.random()}"
    val foreground = "wallet-${Uuid.random()}"
    val worker = "wallet-${Uuid.random()}"
    val committed = "a".repeat(512 * 1024)
    try {
        open(source).use { driver ->
            val queries = WalletPersistenceDatabase(driver).walletPersistenceQueries
            driver.execute(null, "PRAGMA cache_size = 3", 0)
            queries.insertDid("did:example:keep", committed)
            queries.transaction {
                driver.execute(null, "UPDATE dids SET document = replace(document, 'a', 'b')", 0)
                for (target in listOf(foreground, worker)) {
                    val header = copyDatabaseAndJournal(source, target)
                    assertContentEquals("d9d505f920a163d7".hexToByteArray(), header, "Expected a hot SQLite rollback journal")
                }
            }
        }
        fun checkCommitted(driver: SqlDriver) = driver.use {
            val row = WalletPersistenceDatabase(it).walletPersistenceQueries.selectDidByDid("did:example:keep").executeAsOne()
            assertTrue(row.document == committed, "Recovery must restore the committed pages")
        }
        checkCommitted(open(foreground))
        checkCommitted(requireNotNull(maintenance(worker)))
    } finally {
        listOf(source, foreground, worker).forEach(delete)
    }
}
