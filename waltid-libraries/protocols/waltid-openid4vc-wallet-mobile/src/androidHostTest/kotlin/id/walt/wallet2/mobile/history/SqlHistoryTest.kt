package id.walt.wallet2.mobile.history

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.wallet2.history.*
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class SqlHistoryTest {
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
            assertFails { store.get(original.id) }
            assertFails { store.verifiedPortable(original.id) }
        } finally { driver.close() }
    }
}
