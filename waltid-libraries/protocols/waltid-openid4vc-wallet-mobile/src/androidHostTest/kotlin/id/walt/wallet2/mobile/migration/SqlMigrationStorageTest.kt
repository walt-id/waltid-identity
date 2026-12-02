package id.walt.wallet2.mobile.migration

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.SdJwtExamples
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.mobile.CredentialStoreAccessException
import id.walt.wallet2.mobile.WalletFailure
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SqlMigrationStorageTest {
    @Test
    fun migrationDeletionReportsAdapterFailuresAsStorageErrors() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            val failure = IllegalStateException("adapter unavailable")
            val credentials = object : WalletCredentialStore by InMemoryCredentialStore() {
                override suspend fun getCredential(id: String): StoredCredential? = throw failure
            }
            val storage = SqlMigrationStorage(WalletPersistenceDatabase(driver).walletPersistenceQueries, credentials)
            val migration = WalletMigration(storage, credentials, emptyList(), null)
            val reported = assertFailsWith<CredentialStoreAccessException> { migration.deleteCredential("pid") }
            assertSame(failure, reported.cause)
            assertEquals(WalletFailure.storage, WalletFailure.classify(reported))
        } finally {
            driver.close()
        }
    }

    @Test
    fun interruptedOverrideDeletionPreservesAReplacementWithDifferentDisclosures() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            WalletPersistenceDatabase.Schema.create(driver)
            val queries = WalletPersistenceDatabase(driver).walletPersistenceQueries
            val credentials = InMemoryCredentialStore()
            val source = SdJwtExamples.sdJwtVcSignedExample2
            val original = StoredCredential("pid", CredentialParser.detectAndParse(source).second)
            val replacement = StoredCredential("pid", CredentialParser.detectAndParse(source.substringBefore('~') + "~").second)
            assertEquals(original.credential.signed, replacement.credential.signed)
            credentials.addCredential(original)
            val interrupted = object : WalletCredentialStore by credentials {
                override suspend fun removeCredential(id: String): Boolean = throw CancellationException("Interrupted before removal")
            }
            val event = buildJsonObject { put("transactionIdentifier", "delete-pid") }
            assertFailsWith<CancellationException> { SqlMigrationStorage(queries, interrupted).deleteWithHistory(original, event) }
            credentials.addCredential(replacement)

            val reopened = SqlMigrationStorage(queries, credentials)
            assertFalse(reopened.recoverOverrideDeletions())
            assertEquals(replacement, credentials.getCredential("pid"))
            assertEquals(0, reopened.historyCount())
            assertTrue(reopened.deleteWithHistory(replacement, event))
            assertEquals(listOf(event), reopened.historyPage(null, 2))
        } finally {
            driver.close()
        }
    }
}
