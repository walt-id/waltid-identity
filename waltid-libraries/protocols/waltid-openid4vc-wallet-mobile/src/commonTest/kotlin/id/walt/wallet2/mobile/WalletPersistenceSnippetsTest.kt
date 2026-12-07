package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class WalletPersistenceSnippetsTest {

    @Test
    fun defaultPersistenceSnippetCompiles() {
        // doc-snippet:start kotlin-default-persistence
        val config = WalletConfiguration(walletId = "consumer-wallet")
        // doc-snippet:end kotlin-default-persistence

        assertEquals("consumer-wallet", config.walletId)
        assertIs<DatabaseKeySource.Managed>(config.persistence.databaseKeySource)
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

        assertIs<DatabaseKeySource.Provided>(config.persistence.databaseKeySource)
    }

    @Test
    fun customCredentialStoreSnippetCompiles() {
        // doc-snippet:start kotlin-custom-credential-store
        val config = WalletConfiguration(
            walletId = "consumer-wallet",
            persistence = WalletPersistence(
                credentialStore = appStores::credentials
            )
        )
        // doc-snippet:end kotlin-custom-credential-store

        assertSame(appCredentialStore, config.persistence.credentialStore?.invoke(config.walletId))
    }

    @Test
    fun credentialAndDidStoreOverridesSnippetCompiles() {
        // doc-snippet:start kotlin-store-overrides
        val config = WalletConfiguration(
            walletId = "consumer-wallet",
            persistence = WalletPersistence(
                credentialStore = appStores::credentials,
                didStore = appStores::dids,
            )
        )
        // doc-snippet:end kotlin-store-overrides

        assertSame(appCredentialStore, config.persistence.credentialStore?.invoke(config.walletId))
        assertSame(appDidStore, config.persistence.didStore?.invoke(config.walletId))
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

private val appStores = object {
    fun credentials(walletId: String): InMemoryCredentialStore {
        require(walletId == "consumer-wallet")
        return appCredentialStore
    }

    fun dids(walletId: String): InMemoryDidStore {
        require(walletId == "consumer-wallet")
        return appDidStore
    }
}

private val appCredentialStore = InMemoryCredentialStore()
private val appDidStore = InMemoryDidStore()
