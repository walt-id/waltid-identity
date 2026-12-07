package id.walt.wallet2.mobile.test

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.platform.app.InstrumentationRegistry
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.open
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.mobile.identity.WalletKeyAuthorization
import id.walt.wallet2.mobile.identity.SigningIdentity
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.AndroidDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import id.walt.wallet2.persistence.stores.DriverFactory
import id.walt.wallet2.persistence.stores.checkPreviewIsRefused
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test

class WalletEncryptionTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun previewSchemaIsLeftUntouched() {
        val factory = DriverFactory(context)
        val name = "preview_schema_${java.util.UUID.randomUUID()}"
        val key = DatabaseEncryptionKey(name, ByteArray(32) { it.toByte() })
        try {
            var original: ByteArray? = null
            val file = File(context.noBackupFilesDir, "$name.db")
            checkPreviewIsRefused {
                if (file.exists()) original = file.readBytes()
                factory.createEncryptedDriver(name, key)
            }
            assertContentEquals(requireNotNull(original), file.readBytes())
        } finally {
            factory.deleteDatabase(name)
        }
    }

    @Test
    fun emptyProviderCannotCreateAPlaintextWallet() = runBlocking {
        val id = "empty-provider-test"
        val name = "wallet_$id"
        val provider = object : DatabaseEncryptionKeyProvider {
            override suspend fun getOrCreateKey(walletId: String, databaseName: String) =
                DatabaseEncryptionKey("empty", byteArrayOf())
            override suspend fun deleteKey(walletId: String, databaseName: String) = Unit
        }
        val config = WalletConfiguration(
            walletId = id,
            persistence = WalletPersistence(databaseKeySource = DatabaseKeySource.Provided(provider)),
        )
        deleteDatabaseFiles("$name.db")
        try {
            assertFailsWith<IllegalArgumentException> { Wallet.open(context, config).close() }
            assertFalse(databaseFiles("$name.db").any(File::exists))
        } finally {
            deleteDatabaseFiles("$name.db")
        }
    }

    @Test
    fun concurrentManagedOpensKeepTheKeyThatEncryptedTheDatabase() = runBlocking {
        val id = "concurrent-key-test"
        val name = "wallet_$id"
        val config = WalletConfiguration(
            walletId = id,
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
        )
        val provider = AndroidDatabaseEncryptionKeyProvider(context)
        deleteDatabaseFiles("$name.db")
        provider.deleteKey(id, name)
        try {
            val start = CyclicBarrier(2)
            val peer = async(Dispatchers.IO) {
                start.await(15, TimeUnit.SECONDS)
                Wallet.open(context, config).close()
            }
            start.await(15, TimeUnit.SECONDS)
            val first = Wallet.open(context, config)
            val identity = try {
                first.signingIdentity.initialize().activeIdentity()
            } finally {
                first.close()
            }
            peer.await()
            val reopened = Wallet.open(context, config)
            assertEquals(identity, reopened.signingIdentity.initialize().activeIdentity())
            reopened.deleteLocalData()
        } finally {
            deleteDatabaseFiles("$name.db")
            provider.deleteKey(id, name)
        }
    }

    @Test
    fun missingManagedKeyNeverReplacesTheLostKeyOfAnExistingDatabase() = runBlocking {
        val id = "missing-managed-key-test"
        val name = "wallet_$id"
        val provider = AndroidDatabaseEncryptionKeyProvider(context)
        val config = WalletConfiguration(walletId = id)
        deleteDatabaseFiles("$name.db")
        try {
            Wallet.open(context, config).close()
            val database = databaseFiles("$name.db").single { it.isFile && it.name == "$name.db" }
            val bytes = database.readBytes()
            provider.deleteKey(id, name)
            assertFailsWith<WalletPersistenceException.DatabaseKeyMissing> { Wallet.open(context, config).close() }
            assertNull(provider.readExistingKey(id, name))
            assertContentEquals(bytes, database.readBytes())
        } finally {
            deleteDatabaseFiles("$name.db")
            provider.deleteKey(id, name)
        }
    }

    @Test
    fun managedAndroidDatabaseKeyIsReusedAndDeleted() = runBlocking {
        val provider = AndroidDatabaseEncryptionKeyProvider(context)
        val walletId = "android-encryption-key-test"
        val databaseName = "wallet_$walletId"

        provider.deleteKey(walletId, databaseName)

        val first = provider.getOrCreateKey(walletId, databaseName)
        val second = provider.getOrCreateKey(walletId, databaseName)
        assertContentEquals(first.material, second.material)

        provider.deleteKey(walletId, databaseName)

        val regenerated = provider.getOrCreateKey(walletId, databaseName)
        assertFalse(first.material.contentEquals(regenerated.material))

        provider.deleteKey(walletId, databaseName)
    }

    @Test
    fun managedAndroidDatabaseKeyCreationFailsWhenKeyCannotBePersisted() = runBlocking {
        val walletId = "android-encryption-key-persist-failure-test"

        val name = "wallet_$walletId"
        val provider = AndroidDatabaseEncryptionKeyProvider(context)
        provider.deleteKey(walletId, name)
        try {
            assertFailsWith<WalletPersistenceException.EncryptionConfigurationFailed> {
                AndroidDatabaseEncryptionKeyProvider(FailingPreferencesContext(context)).getOrCreateKey(walletId, name)
            }
            assertNull(provider.readExistingKey(walletId, name))
            val key = provider.getOrCreateKey(walletId, name)
            assertEquals(key, AndroidDatabaseEncryptionKeyProvider(context).readExistingKey(walletId, name))
        } finally {
            provider.deleteKey(walletId, name)
        }
    }

    @Test
    fun encryptedAndroidDatabaseCannotBeOpenedByPlainSqlite() {
        val databaseName = "wallet_android_encryption_plain_sqlite_test"
        val databaseFile = context.getDatabasePath("$databaseName.db")
        context.deleteDatabase("$databaseName.db")

        val driver = DriverFactory(context).createEncryptedDriver(
            databaseName = databaseName,
            encryptionKey = DatabaseEncryptionKey(
                keyId = "test-key",
                material = ByteArray(32) { index -> index.toByte() },
            ),
            isDeviceLocal = false,
            walletId = databaseName,
        )
        val database = WalletPersistenceDatabase(driver)
        database.walletPersistenceQueries.insertDid(
            did = "did:example:encrypted",
            document = """{"id":"did:example:encrypted"}""",
        )
        driver.close()

        assertFailsWith<SQLiteException> {
            SQLiteDatabase.openDatabase(
                databaseFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            ).use { plainDb ->
                plainDb.rawQuery("SELECT document FROM dids", emptyArray()).use { cursor ->
                    cursor.moveToFirst()
                }
            }
        }

        context.deleteDatabase("$databaseName.db")
    }

    @Test
    fun encryptedAndroidDatabasePreservesNullableCredentialFields() {
        val databaseName = "wallet_android_encryption_null_fields_test"
        val factory = DriverFactory(context)
        factory.deleteDatabase(databaseName, isDeviceLocal = false)
        val driver = factory.createEncryptedDriver(
            databaseName = databaseName,
            encryptionKey = DatabaseEncryptionKey(
                keyId = "null-fields-key",
                material = ByteArray(32) { it.toByte() },
            ),
            isDeviceLocal = false,
            walletId = databaseName,
        )
        try {
            val queries = WalletPersistenceDatabase(driver).walletPersistenceQueries
            queries.insertCredential(
                id = "nullable-credential",
                serialized_credential = "{}",
                format = "vc+sd-jwt",
                label = null,
                added_at = 1L,
                metadata = null,
                holder_key_binding = null,
            )
            val credential = queries.selectCredentialById("nullable-credential").executeAsOne()
            assertEquals("vc+sd-jwt", credential.format)
            assertNull(credential.label)
            assertNull(credential.metadata)
            assertNull(credential.holder_key_binding)
        } finally {
            driver.close()
            factory.deleteDatabase(databaseName, isDeviceLocal = false)
        }
    }

    @Test
    fun encryptedAndroidDatabaseRejectsWrongKeyWithTypedError() {
        val databaseName = "wallet_android_encryption_wrong_key_test"
        context.deleteDatabase("$databaseName.db")

        val rightKey = DatabaseEncryptionKey(
            keyId = "right-key",
            material = ByteArray(32) { index -> index.toByte() },
        )
        val wrongKey = DatabaseEncryptionKey(
            keyId = "wrong-key",
            material = ByteArray(32) { index -> (index + 1).toByte() },
        )

        val driver = DriverFactory(context).createEncryptedDriver(
            databaseName = databaseName,
            encryptionKey = rightKey,
            isDeviceLocal = false,
            walletId = databaseName,
        )
        val database = WalletPersistenceDatabase(driver)
        database.walletPersistenceQueries.insertDid(
            did = "did:example:right-key",
            document = """{"id":"did:example:right-key"}""",
        )
        driver.close()

        assertFailsWith<WalletPersistenceException.DatabaseUnlockFailed> {
            DriverFactory(context).createEncryptedDriver(
                databaseName = databaseName,
                encryptionKey = wrongKey,
                isDeviceLocal = false,
                walletId = "android-wrong-key-wallet",
            )
        }

        val reopened = DriverFactory(context).createEncryptedDriver(
            databaseName, rightKey, isDeviceLocal = false, walletId = databaseName,
        )
        try {
            assertEquals("did:example:right-key", WalletPersistenceDatabase(reopened)
                .walletPersistenceQueries.selectAllDids().executeAsOne().did)
        } finally {
            reopened.close()
            context.deleteDatabase("$databaseName.db")
        }
    }

    @Test
    fun incompleteSidecarDeletionMustBeReportedAndRetryable() {
        val name = "wallet_blocked_sidecar"
        val sidecar = File(context.noBackupFilesDir, "$name.db-journal")
        val blocker = File(sidecar, "in-use")
        sidecar.mkdirs()
        blocker.writeText("synthetic")
        try {
            assertTrue(runCatching { DriverFactory(context).deleteDatabase(name) }.isFailure)
            assertTrue(blocker.isFile)
            blocker.delete()
            sidecar.delete()
            DriverFactory(context).deleteDatabase(name)
        } finally {
            blocker.delete()
            sidecar.delete()
        }
    }

    @Test
    fun deleteWalletRemovesManagedAndroidDatabaseAndKey() = runBlocking {
        val walletId = "android-encryption-delete-test"
        val databaseName = "wallet_$walletId"
        val databaseFileName = "$databaseName.db"
        val provider = AndroidDatabaseEncryptionKeyProvider(context)
        provider.deleteKey(walletId, databaseName)
        deleteDatabaseFiles(databaseFileName)

        val firstKey = provider.getOrCreateKey(walletId, databaseName)
        val wallet = Wallet.open(context,
            WalletConfiguration(
                walletId = walletId,
                keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
            )
        )
        assertTrue(File(context.noBackupFilesDir, databaseFileName).isFile, "Managed wallet must exclude the database from device backup")
        assertFalse(context.getDatabasePath(databaseFileName).exists())

        wallet.deleteLocalData()

        assertFalse(databaseFiles(databaseFileName).any { it.exists() }, "Managed wallet DB files should be deleted")
        val regeneratedKey = provider.getOrCreateKey(walletId, databaseName)
        assertFalse(firstKey.material.contentEquals(regeneratedKey.material), "DB key should be regenerated after wallet deletion")

        provider.deleteKey(walletId, databaseName)
        deleteDatabaseFiles(databaseFileName)
    }

    @Test
    fun providedAndroidDatabaseKeyOpensEncryptedWalletAndIsDeleted() = runBlocking {
        val walletId = "android-provided-key-test"
        val databaseName = "wallet_$walletId"
        val databaseFileName = "$databaseName.db"
        val provider = RecordingDatabaseKeyProvider(
            DatabaseEncryptionKey(
                keyId = "provided-key",
                material = ByteArray(32) { index -> (index + 3).toByte() },
            )
        )
        deleteDatabaseFiles(databaseFileName)

        val config = WalletConfiguration(
            walletId = walletId,
            persistence = WalletPersistence(
                databaseKeySource = DatabaseKeySource.Provided(provider),
            ),
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
        )
        val wallet = Wallet.open(context, config)

        val bootstrap = wallet.signingIdentity.initialize().activeIdentity()
        wallet.close()
        val reopenedWallet = Wallet.open(context, config)
        val reopenedBootstrap = reopenedWallet.signingIdentity.initialize().activeIdentity()

        assertEquals(bootstrap, reopenedBootstrap)
        assertEquals(listOf("$walletId:$databaseName", "$walletId:$databaseName"), provider.requestedKeys)
        reopenedWallet.deleteLocalData()
        assertEquals(listOf("$walletId:$databaseName"), provider.deletedKeys)
        assertFalse(databaseFiles(databaseFileName).any { it.exists() }, "Provided-key wallet DB files should be deleted")

        deleteDatabaseFiles(databaseFileName)
    }

    @Test
    fun customAndroidCredentialStoreRetainsPlatformSigningKeys() = runBlocking {
        val walletId = "android-custom-credentials-test"
        val databaseName = "wallet_$walletId"
        val databaseFileName = "$databaseName.db"
        val credentialStore = RecordingCredentialStore()
        val config = WalletConfiguration(
            walletId = walletId,
            persistence = WalletPersistence(
                credentialStore = { credentialStore },
            ),
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
        )
        deleteDatabaseFiles(databaseFileName)

        val wallet = Wallet.open(context, config)

        val bootstrap = wallet.signingIdentity.initialize().activeIdentity()
        val credentials = wallet.credentials()
        wallet.close()
        val reopenedWallet = Wallet.open(context, config)
        val reopenedBootstrap = reopenedWallet.signingIdentity.initialize().activeIdentity()
        val reopenedCredentials = reopenedWallet.credentials()

        assertTrue(bootstrap.did.startsWith("did:"), "Custom credential stores should keep Android platform signing keys")
        assertEquals(emptyList(), credentials)
        assertEquals(bootstrap.did, reopenedBootstrap.did, "Default DID store should survive wallet recreation")
        assertEquals(bootstrap.keyId, reopenedBootstrap.keyId, "Platform signing-key reference should survive wallet recreation")
        assertEquals(emptyList(), reopenedCredentials)
        // Registration is off. Only the two explicit reads should enumerate this custom store.
        assertEquals(2, credentialStore.listCredentialsCalls)

        reopenedWallet.deleteLocalData()
        deleteDatabaseFiles(databaseFileName)
        AndroidDatabaseEncryptionKeyProvider(context).deleteKey(walletId, databaseName)
    }

    private fun deleteDatabaseFiles(databaseFileName: String) {
        databaseFiles(databaseFileName).forEach { file ->
            file.delete()
            file.parentFile?.listFiles { candidate -> candidate.name.startsWith("${file.name}-mj") }
                ?.forEach { it.delete() }
        }
        context.deleteDatabase(databaseFileName)
    }

    private fun databaseFiles(databaseFileName: String): List<File> {
        val baseFiles = listOf(
            context.getDatabasePath(databaseFileName),
            File(context.noBackupFilesDir, databaseFileName),
        )
        return baseFiles.flatMap { file ->
            listOf(
                file,
                File("${file.absolutePath}-journal"),
                File("${file.absolutePath}-shm"),
                File("${file.absolutePath}-wal"),
            )
        }
    }

    private class RecordingDatabaseKeyProvider(
        private val key: DatabaseEncryptionKey,
    ) : DatabaseEncryptionKeyProvider {
        val requestedKeys = mutableListOf<String>()
        val deletedKeys = mutableListOf<String>()

        override suspend fun getOrCreateKey(walletId: String, databaseName: String): DatabaseEncryptionKey {
            requestedKeys += "$walletId:$databaseName"
            return key
        }

        override suspend fun deleteKey(walletId: String, databaseName: String) {
            deletedKeys += "$walletId:$databaseName"
        }
    }

    private class RecordingCredentialStore : WalletCredentialStore {
        var listCredentialsCalls = 0

        override suspend fun getCredential(id: String): StoredCredential? = null

        override suspend fun listCredentials(): Flow<StoredCredential> {
            listCredentialsCalls++
            return emptyList<StoredCredential>().asFlow()
        }

        override suspend fun addCredential(entry: StoredCredential) =
            error("This test only verifies credential-store routing")

        override suspend fun removeCredential(id: String): Boolean = false
    }

    private class FailingPreferencesContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val prefs = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = prefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }

                        override fun commit(): Boolean {
                            // SharedPreferences publishes to memory even when the caller sees a failed commit.
                            editor.commit()
                            return false
                        }
                    }
                }
            }
        }
    }
}

private fun SigningIdentityOperationResult.activeIdentity(): SigningIdentity =
    kotlin.test.assertIs<SigningIdentityOperationResult.Active>(this).identity
