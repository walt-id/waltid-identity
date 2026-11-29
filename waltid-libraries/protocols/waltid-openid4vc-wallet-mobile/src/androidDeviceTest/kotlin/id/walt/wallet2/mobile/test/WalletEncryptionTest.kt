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
import id.walt.wallet2.mobile.WalletFactory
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
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test

class WalletEncryptionTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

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

        assertFailsWith<WalletPersistenceException.EncryptionConfigurationFailed> {
            AndroidDatabaseEncryptionKeyProvider(FailingPreferencesContext(context))
                .getOrCreateKey(walletId, "wallet_$walletId")
        }
        Unit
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
        factory.deleteDatabase(databaseName)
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
            factory.deleteDatabase(databaseName)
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

        val reopened = DriverFactory(context).createEncryptedDriver(databaseName, rightKey, false, databaseName)
        try {
            assertEquals("did:example:right-key", WalletPersistenceDatabase(reopened).walletPersistenceQueries.selectAllDids().executeAsOne().did)
        } finally {
            reopened.close()
        }
        context.deleteDatabase("$databaseName.db")
    }

    @Test
    fun damagedDatabaseAndMissingEnvelopeNeverReplaceTheOriginalWallet() = runBlocking {
        val id = "android-corruption-" + java.util.UUID.randomUUID()
        val name = "wallet_$id"
        val config = WalletConfiguration(walletId = id, keyAuthorization = WalletKeyAuthorization(KeyUseAuthorizationPolicy.None))
        val factory = WalletFactory(context)
        val provider = AndroidDatabaseEncryptionKeyProvider(context)
        val original = factory.open(config)
        val identity = original.signingIdentity.initialize() as SigningIdentityOperationResult.Active
        original.close()
        val file = databaseFiles("$name.db").single { it.isFile && it.name == "$name.db" }
        val backup = file.readBytes()
        val recoveredKey = requireNotNull(provider.readExistingKey(id, name))
        try {
            val damaged = backup.copyOf().also { it.fill(0, 0, minOf(4096, it.size)) }
            file.writeBytes(damaged)
            assertFailsWith<WalletPersistenceException.DatabaseUnlockFailed> { factory.open(config) }
            assertContentEquals(damaged, file.readBytes())
            file.writeBytes(backup)
            provider.deleteKey(id, name)
            assertFailsWith<WalletPersistenceException.DatabaseKeyMissing> { factory.open(config) }
            assertNull(provider.readExistingKey(id, name))
            assertContentEquals(backup, file.readBytes())
            val recovered = factory.open(config.copy(persistence = WalletPersistence(
                databaseKeySource = DatabaseKeySource.Provided(RecordingDatabaseKeyProvider(recoveredKey)))))
            assertEquals(identity.identity, (recovered.signingIdentity.initialize() as SigningIdentityOperationResult.Active).identity)
            recovered.deleteLocalData()
        } finally {
            DriverFactory(context).deleteDatabase(name)
            provider.deleteKey(id, name)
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
        val wallet = WalletFactory(context).open(
            WalletConfiguration(
                walletId = walletId,
                keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
            )
        )
        assertTrue(databaseFiles(databaseFileName).any { it.exists() }, "Encrypted wallet DB should exist before deletion")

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

        val factory = WalletFactory(context)
        val config = WalletConfiguration(
            walletId = walletId,
            persistence = WalletPersistence(
                databaseKeySource = DatabaseKeySource.Provided(provider),
            ),
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
        )
        val wallet = factory.open(config)

        val bootstrap = wallet.signingIdentity.initialize().activeIdentity()
        wallet.close()
        val reopenedWallet = factory.open(config)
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
                credentialStore = credentialStore,
            ),
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
        )
        val factory = WalletFactory(context)
        deleteDatabaseFiles(databaseFileName)

        val wallet = factory.open(config)

        val bootstrap = wallet.signingIdentity.initialize().activeIdentity()
        val credentials = wallet.credentials()
        wallet.close()
        val reopenedWallet = factory.open(config)
        val reopenedBootstrap = reopenedWallet.signingIdentity.initialize().activeIdentity()
        val reopenedCredentials = reopenedWallet.credentials()

        assertTrue(bootstrap.did.startsWith("did:"), "Custom credential stores should keep Android platform signing keys")
        assertEquals(emptyList(), credentials)
        assertEquals(bootstrap.did, reopenedBootstrap.did, "Default DID store should survive wallet recreation")
        assertEquals(bootstrap.keyId, reopenedBootstrap.keyId, "Platform signing-key reference should survive wallet recreation")
        assertEquals(emptyList(), reopenedCredentials)
        // Both initializations refresh credential registration, in addition to the two explicit reads.
        assertEquals(4, credentialStore.listCredentialsCalls)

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

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            FailingSharedPreferences
    }

    private object FailingSharedPreferences : SharedPreferences {
        override fun getString(key: String?, defValue: String?): String? = null

        override fun edit(): SharedPreferences.Editor = FailingEditor

        override fun getAll(): MutableMap<String, *> = mutableMapOf<String, Any>()
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = false
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private object FailingEditor : SharedPreferences.Editor {
        override fun putString(key: String?, value: String?): SharedPreferences.Editor = this
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this
        override fun remove(key: String?): SharedPreferences.Editor = this
        override fun clear(): SharedPreferences.Editor = this
        override fun commit(): Boolean = false
        override fun apply() = Unit
    }
}

private fun SigningIdentityOperationResult.activeIdentity(): SigningIdentity =
    kotlin.test.assertIs<SigningIdentityOperationResult.Active>(this).identity
