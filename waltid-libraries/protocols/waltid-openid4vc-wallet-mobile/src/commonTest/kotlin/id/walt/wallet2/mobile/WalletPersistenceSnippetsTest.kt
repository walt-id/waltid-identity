package id.walt.wallet2.mobile

import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

class WalletPersistenceSnippetsTest {

    @Test
    fun defaultPersistenceSnippetCompiles() {
        // doc-snippet:start kotlin-default-persistence
        val config = WalletConfiguration(walletId = "consumer-wallet")
        // doc-snippet:end kotlin-default-persistence

        assertEquals("consumer-wallet", config.walletId)
        assertIs<DatabaseKeySource.Managed>((config.persistence as WalletPersistence.BuiltIn).databaseKeySource)
    }

    @Test
    fun providedDatabaseKeySnippetCompiles() {
        // doc-snippet:start kotlin-provided-database-key
        class KmsDatabaseKeyProvider : DatabaseEncryptionKeyProvider {
            override suspend fun getOrCreateKey(walletId: String, databaseName: String): DatabaseEncryptionKey {
                val keyBytes = loadOrCreateKeyBytes(walletId, databaseName)
                return DatabaseEncryptionKey(keyId = "$walletId:$databaseName", material = keyBytes)
            }

            override suspend fun deleteKey(walletId: String, databaseName: String) {
                deleteKeyBytes(walletId, databaseName)
            }
        }

        val config = WalletConfiguration(
            walletId = "consumer-wallet",
            persistence = WalletPersistence(
                databaseKeySource = DatabaseKeySource.Provided(
                    provider = KmsDatabaseKeyProvider()
                )
            )
        )
        // doc-snippet:end kotlin-provided-database-key

        assertIs<DatabaseKeySource.Provided>((config.persistence as WalletPersistence.BuiltIn).databaseKeySource)
    }

    @Test
    fun customCredentialStoreSnippetCompiles() {
        // doc-snippet:start kotlin-custom-credential-store
        val config = WalletConfiguration(
            walletId = "consumer-wallet",
            persistence = WalletPersistence(
                credentialStore = appCredentialStore
            )
        )
        // doc-snippet:end kotlin-custom-credential-store

        assertSame(appCredentialStore, (config.persistence as WalletPersistence.BuiltIn).credentialStore)
    }

    @Test
    fun credentialAndDidStoreOverridesSnippetCompiles() {
        // doc-snippet:start kotlin-store-overrides
        val config = WalletConfiguration(
            walletId = "consumer-wallet",
            persistence = WalletPersistence(
                credentialStore = appCredentialStore,
                didStore = appDidStore,
            )
        )
        // doc-snippet:end kotlin-store-overrides

        assertSame(appCredentialStore, (config.persistence as WalletPersistence.BuiltIn).credentialStore)
        assertSame(appDidStore, (config.persistence as WalletPersistence.BuiltIn).didStore)
    }
}

private fun loadOrCreateKeyBytes(walletId: String, databaseName: String): ByteArray {
    require(walletId.isNotBlank())
    require(databaseName.isNotBlank())
    return ByteArray(32)
}

private fun deleteKeyBytes(walletId: String, databaseName: String) {
    require(walletId.isNotBlank())
    require(databaseName.isNotBlank())
}

private val appCredentialStore = object : WalletCredentialStore {
    override suspend fun getCredential(id: String): StoredCredential? = null

    override suspend fun listCredentials(): Flow<StoredCredential> = emptyFlow()

    override suspend fun addCredential(entry: StoredCredential) = Unit

    override suspend fun removeCredential(id: String): Boolean = false
}

private val appDidStore = object : WalletDidStore {
    override suspend fun getDid(did: String): WalletDidEntry? = null

    override suspend fun listDids(): Flow<WalletDidEntry> = emptyFlow()

    override suspend fun addDid(entry: WalletDidEntry) = Unit

    override suspend fun removeDid(did: String): Boolean = false
}
