package id.walt.wallet2.mobile.history

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.SdJwtExamples
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletKeyStore
import id.walt.wallet2.history.*
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.ProximityRequestProcessorTest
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
         "interactingPartyContact":["AT","qa@example.invalid"],"isIntermediary":false,
         "registrarURL":"https://example.invalid/r","purpose":"Age check","privacyPolicy":{"type":"http://data.europa.eu/eudi/policy/privacy-statement","policyURI":"https://example.invalid/"},
         "dpaName":"Example authority","dpaCountry":"AT","dpaContact":["authority@example.invalid"],
         "listOfClaimsRequested":[{"credentialIdentifier":"urn:example:id","claims":["age_over_18"]}],
         "listOfClaimsPresented":[{"credentialIdentifier":"urn:example:id","claims":["age_over_18"]}]}
    """).jsonObject
        val signer = receiptKey()
        withDatabase { database ->
            val store = SqlWalletHistory(database.walletPersistenceQueries, "test", ByteArray(32))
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
        }
    }

    @Test fun portableObservationsPassImportValidationAndRemainImportedAfterReopen() = runTest {
        withDatabase { database ->
            fun open() = SqlWalletHistory(database.walletPersistenceQueries, "destination", ByteArray(32) { 5 })
            val source = listOf("Presentation", "CredentialIssuance", "CredentialReissuance", "CredentialDeletion",
                "KeyLifecycle", "StatusListSync", "SecurityException", "DPAReport").map { type ->
                WalletHistoryEvent(type = type, facts = HistoryFacts(HistoryOutcome.Prepared),
                    links = HistoryLinks(relatedId = "source-only"))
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
        }
    }

    private suspend fun receiptKey() = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(GenerateSoftwareKeyRequest(
        KeyId("receipt"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)))

    @Test fun nearbySendRemainsReportableWithoutReaderConfirmation() = runTest {
        val events = ProximityRequestProcessorTest().sentHistory()
        withDatabase { db ->
            fun open() = SqlWalletHistory(db.walletPersistenceQueries, "nearby", ByteArray(32))
            val store = open()
            events.forEach { store.record(it) }
            store.close()
            val reopened = open()
            val entry = reopened.page(null, null, 1).entries.single()
            assertEquals(entry, reopened.get(events.last().id))
            val facts = assertNotNull(entry.facts)
            assertEquals(HistoryOutcome.DeliveryUnconfirmed, facts.outcome)
            assertEquals("given_name", facts.constructed.single().path.last())
            assertTrue(facts.disclosed.isEmpty())
            validateMigrationHistory(reopened.portableHistory())
            val key = receiptKey()
            val receipt = WalletReceiptSigner.sign(entry, key)
            assertEquals(entry.id, WalletReceiptSigner.verify(receipt.jws, key)["transactionIdentifier"]?.jsonPrimitive?.content)
            reopened.close()
        }
    }

    @Test fun anUnfamiliarKindSurvivesTransferAndRepeatImport() = runTest {
        val source = WalletHistoryEvent(type = "FutureEvent", facts = HistoryFacts(HistoryOutcome.Completed))
        val original = JsonObject(source.portable() + ("walletHistory" to buildJsonObject { put("evidence", "keep") }))
        validateMigrationHistory(listOf(original))
        withDatabase { db ->
            val first = SqlWalletHistory(db.walletPersistenceQueries, "first", ByteArray(32))
            first.appendPortable(original, imported = true)
            val exported = first.portableHistory().single()
            assertEquals(original, exported)
            first.close()
            withDatabase { other ->
                val second = SqlWalletHistory(other.walletPersistenceQueries, "second", ByteArray(32))
                second.appendPortable(exported, imported = true)
                assertEquals(SqlWalletHistory.Merge.AlreadyPresent, second.appendPortable(original, imported = true))
                assertEquals("OtherTransaction", second.get(source.id)?.type)
                second.close()
            }
        }
    }

    @Test fun historyViewsShareUpdatesAndFilterBeforeLimiting() = runTest {
        withDatabase { db ->
            withDatabase { other ->
                fun view() = SqlWalletHistory(db.walletPersistenceQueries, "A", ByteArray(32) { 3 })
                historyStoreConformance(view(), view(), SqlWalletHistory(other.walletPersistenceQueries, "B", ByteArray(32) { 4 }))
            }
        }
    }

    @Test fun reopeningWithAnotherLocaleKeepsTheOriginalNameLocal() = runTest {
        withDatabase { database ->
            val q = database.walletPersistenceQueries
            val store = SqlWalletHistory(q, "A", ByteArray(32) { 1 }, displayLocales = listOf("en-GB"))
            val card = StoredCredential("private-card", CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second,
                metadata = Json.parseToJsonElement("""{"credentialDisplay":[{"locale":"de","name":"Ausweis"},{"locale":"en","name":"Private title"}]}""").jsonObject)
            val original = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(HistoryOutcome.Completed, approvedPayment = mapOf("payee.name" to "local-only")),
                links = store.presentationLinks(listOf(card)))
            store.record(original)
            store.close()
            val reopened = SqlWalletHistory(q, "A", ByteArray(32) { 1 }, displayLocales = listOf("de"))
            val detail = assertNotNull(reopened.get(original.id)).details()
            assertEquals("Private title", detail.sections.single { it.kind == HistorySection.Kind.Credentials }.rows.single().label)
            val exported = reopened.portableHistory().single().toString()
            assertFalse("Private title" in exported)
            assertFalse("private-card" in exported)
            assertFalse("local-only" in exported)
            assertEquals(original.facts, reopened.get(original.id)?.facts)
            reopened.close()
        }
    }

    @Test fun rejectsAnAlteredRecordBeforeLookupOrExport() = runTest {
        withDatabase { database ->
            val q = database.walletPersistenceQueries
            val store = SqlWalletHistory(q, "A", ByteArray(32) { 1 })
            val original = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(HistoryOutcome.Completed))
            store.record(original)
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
            assertFailsWith<HistoryIntegrityFailure> { store.portableHistory() }
            assertTrue(store.purge(original.id))
            val incident = store.page("SecurityException", null, 2).entries.single()
            assertEquals(HistoryReason.IntegrityFailure, incident.facts?.reason)
            assertFalse(incident.reportable)
        }
    }

    private inline fun withDatabase(block: (WalletPersistenceDatabase) -> Unit) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            WalletPersistenceDatabase.Schema.create(driver)
            block(WalletPersistenceDatabase(driver))
        }
    }
}
