package id.walt.wallet2.mobile.test

import androidx.test.platform.app.InstrumentationRegistry
import android.net.Uri
import android.os.Bundle
import id.walt.credentials.formats.W3C11
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.persistence.consumer.AndroidHostStore
import id.walt.wallet2.handlers.AtomicWalletIssuanceSessionCreationStore
import id.walt.wallet2.handlers.WalletIssuanceSessionRecord
import id.walt.wallet2.handlers.WalletIssuanceSessionRecordKind
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.WalletFactory
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenancePreference
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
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

    private fun peer(method: String, wallet: String, host: Boolean = false) = requireNotNull(context.contentResolver.call(
        Uri.parse("content://" + context.packageName + ".storage-peer"), method, wallet, Bundle().apply { putBoolean("host", host) }))

    @Test fun damagedHostFileSurvivesOpenAndCanBeRecovered() = runBlocking {
        val id = "recover-" + Uuid.random()
        val factory = WalletFactory(context)
        val store = AndroidHostStore(context)
        val config = WalletConfiguration(walletId = id, persistence = WalletPersistence.hostManaged(store),
            keyAuthorization = WalletKeyAuthorization(KeyUseAuthorizationPolicy.None))
        val first = factory.open(config)
        val identity = assertIs<SigningIdentityOperationResult.Active>(first.signingIdentity.initialize()).identity
        first.close()
        val name = java.security.MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = File(context.noBackupFilesDir, "host-wallets/$name.sqlite")
        val saved = file.readBytes()
        val damaged = saved.copyOf().also { "invalid fixture!".encodeToByteArray().copyInto(it) }
        try {
            file.writeBytes(damaged)
            assertEquals(HostWalletStorageFailure.CORRUPT, assertFailsWith<HostWalletStorageException> { store.open(id) }.reason)
            assertContentEquals(damaged, file.readBytes())
        } finally { file.writeBytes(saved) }
        val reopened = factory.open(config)
        try { assertEquals(identity, assertIs<SigningIdentityOperationResult.Active>(reopened.signingIdentity.initialize()).identity) }
        finally { reopened.deleteLocalData() }
    }

    @Test fun providerDeletionSurvivesTerminationAfterTheDatabaseIsGone() = runBlocking {
        val id = "interrupted-provider-" + Uuid.random()
        val pid = peer("interruptKeyDeletion", id).getInt("pid")
        withTimeout(10_000) { while (File("/proc/$pid").exists()) delay(50) }
        val factory = WalletFactory(context)
        assertFailsWith<IllegalStateException> { factory.open(WalletConfiguration(walletId = id)) }
        val provider = TestDatabaseKey()
        val wallet = factory.open(WalletConfiguration(walletId = id, persistence = WalletPersistence(DatabaseKeySource.Provided(provider))))
        assertEquals(listOf("delete", "get"), provider.calls)
        wallet.deleteLocalData()
        assertEquals(listOf("delete", "get", "delete"), provider.calls)
    }

    @Test fun individualAndCombinedOverridesReopenAndKeepTheirBackgroundPolicy() = runBlocking {
        val factory = WalletFactory(context)
        val credentials = InMemoryCredentialStore()
        val dids = InMemoryDidStore()
        val stored = StoredCredential("external-pid", W3C11(credentialData = Json.parseToJsonElement(
            """{"@context":["https://www.w3.org/2018/credentials/v1"],"type":["VerifiableCredential"],"issuer":"did:example:fixture","credentialSubject":{"id":"did:example:holder"}}"""
        ).jsonObject, signature = null, signed = null))
        for (backend in listOf(WalletPersistence(credentialStore = credentials), WalletPersistence(didStore = dids),
            WalletPersistence(credentialStore = credentials, didStore = dids))) {
            val config = WalletConfiguration(walletId = "overrides-" + Uuid.random(), persistence = backend,
                keyAuthorization = WalletKeyAuthorization(KeyUseAuthorizationPolicy.None))
            val wallet = factory.open(config)
            val identity = assertIs<SigningIdentityOperationResult.Active>(wallet.signingIdentity.initialize()).identity
            backend.credentialStore?.addCredential(stored)
            if (backend.didStore != null) assertNotNull(dids.getDid(identity.did))
            val grant = wallet.setCredentialStatusMaintenance(CredentialStatusMaintenancePreference.ENABLED)?.binding
            assertEquals(backend.credentialStore == null, grant != null)
            wallet.close()
            val reopened = factory.open(config)
            try {
                assertEquals(identity, assertIs<SigningIdentityOperationResult.Active>(reopened.signingIdentity.initialize()).identity)
                assertEquals(if (backend.credentialStore == null) emptyList() else listOf(stored.id),
                    reopened.credentialsPage(limit = 1).map { it.id })
                assertEquals(grant, reopened.credentialStatusMaintenanceEnrollment()?.binding)
            } finally { reopened.deleteLocalData() }
            assertNull(credentials.getCredential(stored.id))
            assertNull(dids.getDid(identity.did))
        }
    }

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
            val grant = original.setCredentialStatusMaintenance(CredentialStatusMaintenancePreference.ENABLED)
            assertEquals(!host, grant?.binding != null)
            val identity = assertIs<SigningIdentityOperationResult.Active>(original.signingIdentity.initialize()).identity
            val unrelated = assertIs<SigningIdentityOperationResult.Active>(other.signingIdentity.initialize()).identity
            assertNotEquals(android.os.Process.myPid(), peer("hold", config.walletId, host).getInt("pid"))
            try {
                assertFailsWith<IllegalStateException> { original.deleteLocalData() }
                assertEquals(identity, assertIs<SigningIdentityOperationResult.Active>(original.signingIdentity.initialize()).identity)
            } finally { peer("release", config.walletId, host) }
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
