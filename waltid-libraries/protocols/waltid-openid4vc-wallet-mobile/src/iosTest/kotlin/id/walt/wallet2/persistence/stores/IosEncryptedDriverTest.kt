package id.walt.wallet2.persistence.stores

import co.touchlab.sqliter.DatabaseFileContext
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.open
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readBytes
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.dataWithContentsOfFile
import platform.posix.S_IRWXU
import platform.posix.chmod

class IosEncryptedDriverTest {
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun interruptedEncryptedWriteRecoversOnForegroundAndMaintenanceOpen() {
        val factory = DriverFactory()
        val key = DatabaseEncryptionKey(ByteArray(32) { it.toByte() })
        val files = NSFileManager.defaultManager
        checkInterruptedWriteRecovery(
            open = { factory.createEncryptedDriver(it, key) },
            maintenance = { factory.openExistingEncryptedDriver(it, factory.existingLocation(), key, it) },
            copyDatabaseAndJournal = { source, target ->
                val from = factory.databasePath(source, source)
                val to = factory.databasePath(target, target)
                assertTrue(files.copyItemAtPath(from, to, null))
                assertTrue(files.copyItemAtPath("$from-journal", "$to-journal", null))
                val journal = assertNotNull(NSData.dataWithContentsOfFile("$to-journal"))
                assertTrue(journal.length >= 8uL)
                journal.bytes!!.readBytes(8)
            },
            delete = { factory.deleteDatabase(it) },
        )
    }

    @Test
    fun foreignSchemaIsLeftUntouched() = runTest {
        val factory = DriverFactory()
        for (version in unsupportedVersions) {
            val id = "preview-${Uuid.random()}"
            val name = "wallet-$id"
            val key = DatabaseEncryptionKey(ByteArray(32) { it.toByte() })
            val path = factory.databasePath(id, name)
            try {
                checkForeignSchemaIsRefused(id, version, key,
                    open = { Wallet.open(it) },
                    driver = { factory.createEncryptedDriver(name, key) },
                    maintenance = { factory.openExistingEncryptedDriver(name, factory.existingLocation(), key, id) },
                    snapshot = { assertNotNull(NSData.dataWithContentsOfFile(path)) },
                )
            } finally {
                factory.deleteDatabase(name)
            }
        }
    }

    @Test
    fun maintenanceRefusesMissingOrWronglyKeyedFilesAndUsesTheExistingSchema() {
        val name = "ios_existing_wallet_${Uuid.random()}"
        val factory = DriverFactory()
        val key = DatabaseEncryptionKey(ByteArray(32) { it.toByte() })
        val location = factory.existingLocation()
        fun open() = factory.openExistingEncryptedDriver(name, location, key, name)
        try {
            assertNull(open())
            val databasePath = DatabaseFileContext.databasePath("$name.db", null)
            assertFalse(NSFileManager.defaultManager.fileExistsAtPath(databasePath))
            val foreground = factory.createEncryptedDriver(name, key)
            try {
                val foregroundQueries = WalletPersistenceDatabase(foreground).walletPersistenceQueries
                foregroundQueries.setCredentialStatusMaintenance(name, "grant")
                val maintenance = assertNotNull(open())
                try {
                    val queries = WalletPersistenceDatabase(maintenance).walletPersistenceQueries
                    queries.transaction {
                        assertEquals("grant", queries.selectCredentialStatusMaintenance(name).executeAsOne().grant_id)
                        queries.setCredentialStatusMaintenance(name, null)
                    }
                    assertNull(foregroundQueries.selectCredentialStatusMaintenance(name).executeAsOne().grant_id)
                } finally {
                    maintenance.close()
                }
                assertFailsWith<StatusMaintenanceStorageException> {
                    factory.openExistingEncryptedDriver(name, location, DatabaseEncryptionKey(ByteArray(32)), name)
                }
            } finally {
                foreground.close()
            }
        } finally {
            factory.deleteDatabase(name)
        }
        assertNull(open())
    }

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun maintenanceDefersWhenTheDatabaseParentIsInaccessible() {
        val name = "ios_inaccessible_wallet_${Uuid.random()}"
        val factory = DriverFactory()
        val key = DatabaseEncryptionKey(ByteArray(32) { it.toByte() })
        val databasePath = DatabaseFileContext.databasePath("$name.db", null)
        val isolatedDirectory = "$databasePath-directory"
        val isolatedDatabase = "$isolatedDirectory/wallet.db"
        val files = NSFileManager.defaultManager
        fun open() = factory.openExistingEncryptedDriver(name, factory.existingLocation(), key, name)

        try {
            factory.createEncryptedDriver(name, key).close()
            assertTrue(files.createDirectoryAtPath(isolatedDirectory, false, null, null))
            assertTrue(files.moveItemAtPath(databasePath, isolatedDatabase, null))
            // Keep the permission change confined to this test's database.
            assertTrue(files.createSymbolicLinkAtPath(databasePath, isolatedDatabase, null))
            try {
                assertEquals(0, chmod(isolatedDirectory, 0u))
                assertFailsWith<StatusMaintenanceStorageException> { open() }
            } finally {
                assertEquals(0, chmod(isolatedDirectory, S_IRWXU.toUShort()))
            }
            assertNotNull(open()).close()
        } finally {
            factory.deleteDatabase(name)
            files.removeItemAtPath(isolatedDirectory, null)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun erasureReportsAnUndeletableSidecarAndAllowsRetry() {
        val name = "ios_erase_${Uuid.random()}"
        val factory = DriverFactory()
        val path = factory.databasePath(name, name)
        val sidecar = "$path-wal"
        val files = NSFileManager.defaultManager
        factory.createEncryptedDriver(name, DatabaseEncryptionKey(ByteArray(32) { it.toByte() })).close()
        try {
            assertTrue(files.createDirectoryAtPath(sidecar, false, null, null))
            assertTrue(files.createDirectoryAtPath("$sidecar/keep", false, null, null))
            assertFailsWith<IllegalStateException> { factory.deleteDatabase(name) }
            assertTrue(files.fileExistsAtPath("$sidecar/keep"))
            assertTrue(files.fileExistsAtPath(path))
            assertTrue(files.removeItemAtPath(sidecar, null))
            factory.deleteDatabase(name)
            assertFalse(files.fileExistsAtPath(path))
            factory.deleteDatabase(name)
        } finally {
            files.removeItemAtPath(sidecar, null)
            factory.deleteDatabase(name)
        }
    }

    @Test
    fun encryptedIosDatabaseRejectsWrongKeyWithTypedError() {
        val databaseName = "ios_encrypted_driver_${Uuid.random()}"
        val correctKey = DatabaseEncryptionKey(
            material = ByteArray(32) { it.toByte() },
        )
        val wrongKey = DatabaseEncryptionKey(
            material = ByteArray(32) { (it + 1).toByte() },
        )

        DriverFactory().createEncryptedDriver(
            databaseName = databaseName,
            encryptionKey = correctKey,
            isDeviceLocal = true,
            walletId = databaseName,
        ).close()

        assertFailsWith<WalletPersistenceException.DatabaseUnlockFailed> {
            DriverFactory().createEncryptedDriver(
                databaseName = databaseName,
                encryptionKey = wrongKey,
                isDeviceLocal = true,
                walletId = databaseName,
            )
        }
    }
}
