package id.walt.wallet2.mobile.history

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.wallet2.history.*
import id.walt.wallet2.data.WalletKeyStore
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletWriter
import id.walt.wallet2.mobile.migration.WalletMigration
import id.walt.wallet2.persistence.keys.PolicyAwareWalletKeyStore
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class SqlHistoryTest {
    @Test fun portableObservationsPassImportValidationAndRemainImportedAfterReopen() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            WalletPersistenceDatabase.Schema.create(driver)
            val database = WalletPersistenceDatabase(driver)
            fun open() = SqlWalletHistory(database.walletPersistenceQueries, "destination", ByteArray(32) { 5 })
            val source = listOf("Presentation", "CredentialIssuance", "CredentialReissuance", "CredentialDeletion",
                "KeyLifecycle", "StatusListSync", "SecurityException", "DPAReport").map { type ->
                WalletHistoryEvent(type = type, facts = HistoryFacts(HistoryOutcome.Prepared),
                    links = HistoryLinks(credentialIds = listOf("source-only")))
            }
            val portable = source.map { it.portable() }
            id.walt.wallet2.mobile.migration.validateMigrationHistory(portable)
            val destination = open()
            repeat(2) { portable.forEach { destination.appendPortable(it, imported = true) } }
            destination.close()
            val reopened = open()
            assertEquals(source.size, reopened.page(null, null, 20).entries.size)
            source.forEach { original ->
                val imported = assertNotNull(reopened.get(original.id))
                assertEquals(HistoryProvenance.Imported, imported.provenance)
                assertEquals(original.type, imported.type)
                assertEquals(original.facts, imported.facts)
                assertEquals(HistoryLinks(), imported.links)
            }
            assertTrue(reopened.purge(source.first().id))
            reopened.appendPortable(portable.first(), imported = true)
            assertNull(reopened.get(source.first().id))
            reopened.close()
        } finally { driver.close() }
    }

    @Test fun sameStoreSurvivesReopenAndFiltersBeforeLimiting() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val otherDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            WalletPersistenceDatabase.Schema.create(driver)
            WalletPersistenceDatabase.Schema.create(otherDriver)
            val db = WalletPersistenceDatabase(driver)
            val other = SqlWalletHistory(WalletPersistenceDatabase(otherDriver).walletPersistenceQueries, "B", ByteArray(32) { 4 })
            historyStoreConformance({ SqlWalletHistory(db.walletPersistenceQueries, "A", ByteArray(32) { 3 }) }, other)
        } finally { driver.close(); otherDriver.close() }
    }

    @Test fun rejectsAnAlteredRecordBeforeLookupOrExportAndRetainsImportOrigin() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            WalletPersistenceDatabase.Schema.create(driver)
            val q = WalletPersistenceDatabase(driver).walletPersistenceQueries
            val store = SqlWalletHistory(q, "A", ByteArray(32) { 1 })
            val original = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(HistoryOutcome.Completed),
                links = HistoryLinks(credentialIds = listOf("private-card")))
            store.record(original)
            assertFalse(store.verifiedPortable(original.id).toString().contains("private-card"))
            val imported = original.copy(id = "imported")
            store.appendPortable(imported.portable(), true)
            assertEquals(HistoryProvenance.Imported, store.get("imported")?.provenance)
            assertEquals(HistoryLinks(), store.get("imported")?.links)
            val edited = original.copy(facts = original.facts.copy(outcome = HistoryOutcome.Declined))
            q.updateLocalWalletHistory(edited.portable().toString(), original.id)
            val credentials = InMemoryCredentialStore()
            val unusedKeys = object : PolicyAwareWalletKeyStore, WalletKeyStore by InMemoryKeyStore() {
                override suspend fun keyUseAuthorizationPolicy(keyId: String) = null
            }
            var signerRequests = 0
            val wallet = Wallet("A", unusedKeys, InMemoryDidStore(), credentials,
                migrationStore = WalletMigration(q, credentials, emptyList(), null, WalletWriter(q), store),
                receiptKey = { signerRequests++; error("A damaged record reached the signer") })
            repeat(2) { assertFailsWith<HistoryIntegrityFailure> { wallet.prepareHistoryReport(original.id) } }
            assertEquals(0, signerRequests)
            assertFailsWith<HistoryIntegrityFailure> { store.verifiedPortable(original.id) }
            assertTrue(store.purge(original.id))
            val incident = store.page("SecurityException", null, 2).entries.single()
            assertEquals(HistoryReason.IntegrityFailure, incident.facts?.reason)
            assertFalse(incident.reportable)
        } finally { driver.close() }
    }
}
