package id.walt.wallet2.mobile.history

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.wallet2.history.*
import id.walt.wallet2.data.WalletKeyStore
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletFailure
import id.walt.wallet2.mobile.WalletWriter
import id.walt.wallet2.mobile.migration.WalletMigration
import id.walt.wallet2.mobile.migration.validateMigrationHistory
import id.walt.wallet2.persistence.keys.PolicyAwareWalletKeyStore
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class SqlHistoryTest {
    @Test fun importedPresentationsPreserveOriginalTimeAndClaimsInSignedExcerpt() = runTest {
        val source = Json.parseToJsonElement("""
        {"transactionIdentifier":"source-id","time":"2025-07-29T09:11:20","transactionType":"Presentation",
         "transactionResult":"Completed","interactingPartyIdentifier":{"type":"example","identifier":"org42"},
         "interactingPartyType":"ServiceProvider","interactingPartyName":"Example City",
         "interactingPartyContact":["qa@example.invalid"],"isIntermediary":false,
         "registrarURL":"https://example.invalid/r","purpose":"Age check","privacyPolicy":{"policyURI":"https://example.invalid/"},
         "dpaName":"Example authority","dpaCountry":"AT","dpaContact":["authority@example.invalid"],
         "listOfClaimsRequested":[{"credentialIdentifier":"urn:example:id","claims":["age_over_18"]}],
         "listOfClaimsPresented":[{"credentialIdentifier":"urn:example:id","claims":["age_over_18"]}]}
    """).jsonObject
        val signer = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(GenerateSoftwareKeyRequest(
            KeyId("receipt"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)))
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            WalletPersistenceDatabase.Schema.create(driver)
            val store = SqlWalletHistory(WalletPersistenceDatabase(driver).walletPersistenceQueries, "test", ByteArray(32))
            val envelope = setOf("transactionIdentifier", "time", "transactionType", "transactionResult")
            for (nested in listOf(false, true)) for (offset in listOf("", "+02:00")) {
                val id = "record-$nested-$offset"
                val time = source.getValue("time").jsonPrimitive.content + offset
                val count = if (nested) 33 else 32
                val names = listOf("age_over_18") + (2 until count).map { "claim_$it" } + "long".repeat(90)
                val groups = buildJsonArray {
                    repeat(count) { index ->
                        add(buildJsonObject {
                            put("credentialIdentifier", "urn:test:$index")
                            put("claims", JsonArray((if (index == 0) names else listOf("field_$index")).map(::JsonPrimitive)))
                        })
                    }
                }
                val record = JsonObject(source + mapOf("listOfClaimsRequested" to groups, "listOfClaimsPresented" to groups))
                val document = buildJsonObject {
                    if (nested) {
                        record.filterKeys { it in envelope }.forEach { (k, v) -> put(k, v) }
                        put("presentation", JsonObject(record - envelope))
                    } else record.forEach { (k, v) -> put(k, v) }
                    put("transactionIdentifier", id)
                    put("time", time)
                }
                validateMigrationHistory(listOf(document))
                store.appendPortable(document, true)
                assertEquals(id, store.page("Presentation", null, 1).entries.single().id)
                val entry = assertNotNull(store.get(id))
                assertEquals(time, entry.time)
                assertEquals(HistoryProvenance.Imported, entry.provenance)
                val shared = HistoryDetailRow("Age over 18", "Shared")
                val fields = entry.details().sections.flatMap { it.rows }.filter { it.value == "Shared" }
                assertTrue(shared in fields)
                val receipt = WalletReceiptSigner.sign(entry, signer)
                val verified = WalletReceiptSigner.verify(receipt.jws, signer)
                assertEquals(JsonPrimitive(time), verified["time"])
                assertEquals(JsonPrimitive("Imported"), verified["provenance"])
                val expected = names + (1 until count).map { "field_$it" }
                val sourceRecord = verified.getValue("sourceRecord").jsonObject
                for (field in listOf("requested", "presented")) {
                    assertEquals(expected, sourceRecord.getValue(field).jsonArray.map {
                        it.jsonObject.getValue("path").jsonArray.single().jsonPrimitive.content
                    })
                }
                assertEquals(expected.size, fields.size)
                assertEquals(fields, receipt.review().detail.sections.flatMap { it.rows }.filter { it.value == "Shared" })
            }
            store.close()
        } finally { driver.close() }
    }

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
            validateMigrationHistory(portable)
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
            val incident = WalletHistoryEvent(type = "SecurityException",
                facts = HistoryFacts(HistoryOutcome.Failed, HistoryReason.KeyUnavailable))
            reopened.record(incident)
            assertTrue(reopened.purge(incident.id))
            assertNotNull(reopened.get(source.last().id))
            reopened.purgeAll()
            reopened.close()
            val afterPurge = open()
            (portable + incident.portable()).forEach {
                assertEquals(SqlWalletHistory.Merge.Suppressed, afterPurge.appendPortable(it, true))
            }
            assertTrue(afterPurge.page(null, null, 20).entries.isEmpty())
            afterPurge.close()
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
            val original = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(HistoryOutcome.Completed, approvedPayment = mapOf("payee.name" to "local-only")),
                links = HistoryLinks(credentialIds = listOf("private-card")))
            store.record(original)
            assertFalse(store.verifiedPortable(original.id).toString().contains("private-card"))
            assertFalse("local-only" in store.verifiedPortable(original.id).toString())
            assertEquals(original.facts, store.get(original.id)?.facts)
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
            repeat(2) {
                val failure = assertFailsWith<HistoryIntegrityFailure> { wallet.prepareHistoryReport(original.id) }
                assertEquals(WalletFailure.storage, WalletFailure.classify(failure))
            }
            assertEquals(0, signerRequests)
            assertFailsWith<HistoryIntegrityFailure> { store.verifiedPortable(original.id) }
            assertTrue(store.purge(original.id))
            val incident = store.page("SecurityException", null, 2).entries.single()
            assertEquals(HistoryReason.IntegrityFailure, incident.facts?.reason)
            assertFalse(incident.reportable)
        } finally { driver.close() }
    }
}
