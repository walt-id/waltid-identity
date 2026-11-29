package id.walt.wallet2.mobile.test

import androidx.test.platform.app.InstrumentationRegistry
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.persistence.consumer.AndroidHostStore
import id.walt.wallet2.handlers.AtomicWalletIssuanceSessionCreationStore
import id.walt.wallet2.handlers.WalletIssuanceSessionRecord
import id.walt.wallet2.handlers.WalletIssuanceSessionRecordKind
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.WalletFactory
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.mobile.identity.WalletKeyAuthorization
import id.walt.wallet2.mobile.persistence.*
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.AndroidDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory
import id.walt.wallet2.persistence.stores.SqlDelightIssuanceSessionStore
import kotlinx.coroutines.*
import java.io.File
import kotlin.test.*
import kotlin.uuid.Uuid

/** The same operations open independent disk connections in the real encrypted and host backends. */
class PersistenceConformanceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun sqlCipherWallet() = checkBackend(host = false)
    @Test fun applicationOwnedWallet() = checkBackend(host = true)

    private fun checkBackend(host: Boolean) = runBlocking {
        val factory = WalletFactory(context)
        val store = AndroidHostStore(context)
        val config = WalletConfiguration(walletId = "conformance-" + Uuid.random(),
            persistence = if (host) WalletPersistence.hostManaged(store) else WalletPersistence(),
            keyAuthorization = WalletKeyAuthorization(KeyUseAuthorizationPolicy.None))
        val original = factory.open(config)
        val otherConfig = config.copy(walletId = "conformance-" + Uuid.random())
        val other = factory.open(otherConfig)
        val companion = factory.open(config)
        try {
            id.walt.wallet2.mobile.history.historyStoreConformance({ companion.retainedHistory }, other.retainedHistory)
        } finally { companion.close() }
        assertEquals("synthetic-deletion", original.historyPage(type = "CredentialDeletion").entries.single().id)
        assertNull(original.historyEntry("synthetic-request"))

        val dbKeys = AndroidDatabaseEncryptionKeyProvider(context)
        val dbName = "wallet_${config.walletId}"
        val rawConnections = mutableListOf<suspend () -> Unit>()
        suspend fun sessions(): AtomicWalletIssuanceSessionCreationStore {
            if (host) {
                val connection = store.open(config.walletId)
                rawConnections += connection::close
                return HostIssuanceSessionStore(HostRecords(connection))
            }
            val key = requireNotNull(dbKeys.readExistingKey(config.walletId, dbName))
            val driver = DriverFactory(context).createEncryptedDriver(dbName, key, true, config.walletId)
            rawConnections += { driver.close() }
            return SqlDelightIssuanceSessionStore(WalletPersistenceDatabase(driver).walletPersistenceQueries)
        }
        try {
            val identity = assertIs<SigningIdentityOperationResult.Active>(original.signingIdentity.initialize()).identity
            val unrelated = assertIs<SigningIdentityOperationResult.Active>(other.signingIdentity.initialize()).identity
            val peer = factory.open(config)
            try {
                assertFailsWith<IllegalStateException> { original.deleteLocalData() }
                assertEquals(identity, assertIs<SigningIdentityOperationResult.Active>(peer.signingIdentity.initialize()).identity)
                val first = sessions()
                val second = sessions()
                val record = WalletIssuanceSessionRecord("work", "session", WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL, "pending", 1)
                assertTrue(first.putIfAbsent(record))
                assertFalse(second.putIfAbsent(record.copy(payload = "replacement")))
                val done = record.copy(payload = "staged", updatedAtEpochMilliseconds = 2)
                val results = listOf(first, second).map { handle -> async(Dispatchers.IO) { handle.compareAndSet(record, done) } }.awaitAll()
                assertEquals(1, results.count { it })
                assertFalse(first.compareAndSet(record, null))
                assertEquals(done, second.get(record.id))
                assertTrue(second.compareAndSet(done, null))
                assertTrue(first.list().isEmpty())
            } finally {
                rawConnections.forEach { it() }
                peer.close()
            }
            original.close()
            original.deleteLocalData()
            assertEquals(unrelated, assertIs<SigningIdentityOperationResult.Active>(other.signingIdentity.initialize()).identity)
            if (host) {
                assertNull(dbKeys.readExistingKey(config.walletId, dbName))
                assertFalse(File(context.noBackupFilesDir, "$dbName.db").exists())
                assertFalse(context.getDatabasePath("$dbName.db").exists())
            }
        } finally {
            original.deleteLocalData()
            other.deleteLocalData()
        }
    }
}
