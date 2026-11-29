package id.walt.wallet2.mobile.test

import androidx.test.platform.app.InstrumentationRegistry
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.wallet2.history.*
import id.walt.persistence.consumer.AndroidHostStore
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.*
import id.walt.wallet2.mobile.identity.*
import id.walt.wallet2.mobile.issuance.*
import id.walt.wallet2.mobile.migration.*
import id.walt.wallet2.mobile.presentation.*
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import kotlinx.coroutines.runBlocking
import kotlinx.io.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.*
import java.io.File
import java.net.URL
import kotlin.test.*
import kotlin.uuid.Uuid

/** Production wallet factory, managed SQLCipher, ordinary OID4VCI sessions and direct-post verifier. */
class WalletMigrationJourneyTest {
    private var previousLoopbackSetting: String? = null

    @BeforeTest fun enableLocalIssuer() {
        previousLoopbackSetting = System.getProperty("walt.ssrf.allowLoopback")
        System.setProperty("walt.ssrf.allowLoopback", "true")
    }

    @AfterTest fun restoreNetworkSettings() {
        previousLoopbackSetting?.let { System.setProperty("walt.ssrf.allowLoopback", it) }
            ?: System.clearProperty("walt.ssrf.allowLoopback")
    }

    @Test fun historyConsentStaleReviewsAndAtomicConflict() = runBlocking {
        val factory = WalletFactory(InstrumentationRegistry.getInstrumentation().targetContext)
        fun config() = WalletConfiguration(walletId = "migration-regression-" + Uuid.random())
        val first = factory.open(config())
        val second = factory.open(config())
        val password = Uuid.random().toString().toCharArray()
        fun event(id: String, outcome: String) = buildJsonObject {
            put("transactionIdentifier", id); put("time", "2026-01-02T03:04:05Z")
            put("transactionType", "CredentialDeletion"); put("transactionResult", outcome)
            putJsonObject("credentialDeletion") {
                put("credentialIdentifier", "urn:example:test")
                put("credentialIssuerName", "Example"); putJsonObject("credentialIssuerIdentifier") {
                    put("type", "urn:example:issuer"); put("identifier", "demo")
                }
            }
        }
        suspend fun document(vararg events: JsonObject): Buffer {
            val json = buildJsonObject {
                put("transactionLog", JsonArray(events.toList()))
                put("listOfCredentials", JsonArray(emptyList())); put("nonDeviceBoundCredentials", JsonArray(emptyList()))
            }
            return Buffer().also { MigrationDocument.write(json.toString().encodeToByteArray(), password, it) }
        }
        val item = event("first", "Completed")
        val include = MigrationImportSelection(emptySet(), true)
        try {
            val foreignReview = first.previewMigrationImport(document(item), password)
            assertFailsWith<IllegalArgumentException> { second.applyMigrationImport(foreignReview, include) }
            first.applyMigrationImport(foreignReview, MigrationImportSelection(emptySet(), false))
            assertTrue(first.transactionHistory().isEmpty())
            val discarded = first.previewMigrationImport(document(item), password)
            val current = first.previewMigrationImport(document(item), password)
            assertFailsWith<IllegalArgumentException> { first.applyMigrationImport(discarded, include) }
            first.applyMigrationImport(current, include)
            assertEquals(listOf(item), first.transactionHistory())
            val conflict = first.previewMigrationImport(document(event("second", "Completed"), event("first", "NotCompleted")), password)
            assertFailsWith<IllegalArgumentException> { first.applyMigrationImport(conflict, include) }
            assertEquals(listOf(item), first.transactionHistory())
            val beforePurge = first.previewMigrationImport(document(item), password)
            first.purgeTransactionHistory()
            assertFailsWith<IllegalArgumentException> { first.applyMigrationImport(beforePurge, include) }
            assertEquals(0, first.reviewMigrationExport().historyCount)
            assertTrue(second.transactionHistory().isEmpty())
        } finally {
            password.fill(0.toChar()); first.deleteLocalData(); second.deleteLocalData()
        }
    }

    @Test fun moveToFreshWalletAndReissuePidFirst() = runJourney(WalletPersistence())

    @Test fun hostManagedImportResumesOriginalIssuerSession() =
        runJourney(WalletPersistence.hostManaged(AndroidHostStore(InstrumentationRegistry.getInstrumentation().targetContext)))

    private fun runJourney(backend: WalletPersistence) = runBlocking {
        org.junit.Assume.assumeTrue("Run with the controlled migration issuer",
            InstrumentationRegistry.getArguments().getString("migrationFixture") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = "http://localhost:" + (InstrumentationRegistry.getArguments().getString("migrationPort") ?: "18740")
        fun get(path: String): JsonElement = URL(fixture + path).openConnection().apply {
            connectTimeout = 5000
            readTimeout = 5000
        }.getInputStream().bufferedReader().use { Json.parseToJsonElement(it.readText()) }
        fun offer(type: String) = IssuanceRequest(CredentialOfferInput.Uri(get("/offer/" + type).jsonObject.getValue("credentialOffer").jsonPrimitive.content))
        val profiles = Json.decodeFromJsonElement<List<MigrationCredentialProfile>>(get("/profiles"))
        // Provision the independent test CA from the controlled fixture, never from the request's x5c.
        val verifierCa = X509CertificateUtil.parseCertificatePem(get("/history/trust").jsonObject.getValue("pem").jsonPrimitive.content)
        val verifierTrust = ClientIdTrustConfiguration(x509TrustAnchors = InMemoryTrustStore(listOf(verifierCa)))
        fun config(id: String = "migration-" + Uuid.random(), trusted: List<MigrationCredentialProfile> = profiles,
                   persistence: WalletPersistence = backend) = WalletConfiguration(walletId = id, persistence = persistence,
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
            presentation = PresentationConfiguration(verifierTrust),
            issuance = IssuanceConfiguration(migrationProfiles = trusted))
        val factory = WalletFactory(context)
        val sourceConfig = config()
        val source = factory.open(sourceConfig)
        val destinationConfig = config()
        var destination = factory.open(destinationConfig)
        val file = File.createTempFile("migration-", ".jwe", context.cacheDir)
        val path = Path(file.absolutePath)
        val password = get("/interop").jsonObject.getValue("passphrase").jsonPrimitive.content.toCharArray()
        suspend fun review() = SystemFileSystem.source(path).buffered().use { destination.previewMigrationImport(it, password) }
        suspend fun accept(session: IssuanceSession): String = assertIs<WalletIssuanceOutcome.Stored>(
            assertIs<IssuanceSession.PreAuthorized>(session).accept(clientId = "wal1874-test")).credentialIds.single()
        fun counts() = get("/counts").jsonObject.getValue("issued").jsonArray.map { it.jsonPrimitive.content }
        try {
            assertIs<SigningIdentityOperationResult.Active>(source.signingIdentity.initialize())
            val firstCount = counts().size
            val visitor = accept(source.startIssuance(offer("pass")))
            accept(source.startIssuance(offer("badge")))
            accept(source.startIssuance(offer("pid")))
            val removed = accept(source.startIssuance(offer("pass")))
            assertTrue(source.deleteCredential(removed))
            val history = source.transactionHistory()
            assertEquals("CredentialDeletion", history.last().getValue("transactionType").jsonPrimitive.content)
            val legacy = factory.open(config(sourceConfig.walletId, trusted = emptyList()))
            try {
                val inventory = legacy.reviewMigrationExport()
                assertEquals(3, inventory.items.count { it.action == MigrationAction.Unavailable })
                val held = Buffer()
                legacy.exportMigration(inventory, emptySet(), password, held)
                val legacyReview = destination.previewMigrationImport(held, password)
                assertTrue(legacyReview.items.isEmpty())
                legacyReview.discard()
            } finally { legacy.close() }
            val export = source.reviewMigrationExport()
            assertEquals(3, export.items.size)
            assertEquals(listOf(visitor), export.items.filter { it.action == MigrationAction.RestoreFromFile }.map { it.id })
            val withoutValues = Buffer()
            source.exportMigration(export, emptySet(), password, withoutValues)
            val references = destination.previewMigrationImport(withoutValues, password)
            assertEquals(3, references.items.count { it.action == MigrationAction.RequestFromIssuer })
            references.discard()
            SystemFileSystem.sink(path).buffered().use { source.exportMigration(export, setOf(visitor), password, it) }
            suspend fun authenticatedData(input: Source) = Json.decodeFromString<MigrationData>(
                MigrationDocument.read(input, password).decodeToString())
            val original = SystemFileSystem.source(path).buffered().use { authenticatedData(it) }
            assertEquals(setOf("urn:eudi:pid:wal1874:test", "urn:example:migration:staff"),
                original.listOfCredentials.mapTo(mutableSetOf()) { it.credentialIdentifier })
            val wire = original.nonDeviceBoundCredentials.single().credential
            assertTrue(wire.count { it == '~' } >= 2)
            val handoff = URL(fixture + "/interop/kotlin").openConnection() as java.net.HttpURLConnection
            try {
                handoff.requestMethod = "POST"
                handoff.doOutput = true
                handoff.setFixedLengthStreamingMode(file.length())
                handoff.outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
                assertEquals(200, handoff.responseCode)
            } finally { handoff.disconnect() }
            if (InstrumentationRegistry.getArguments().getString("migrationReadSwift") == "true") {
                val swiftReview = URL(fixture + "/interop/swift").openStream().asSource().buffered().use {
                    destination.previewMigrationImport(it, password)
                }
                assertEquals(MigrationAction.RestoreFromFile, swiftReview.items.single().action)
                assertEquals(history.size, swiftReview.historyCount)
                swiftReview.discard()
            }
            SystemFileSystem.source(path).buffered().use { input ->
                assertFailsWith<IllegalArgumentException> { destination.previewMigrationImport(input, "wrong".toCharArray()) }
            }
            val discarded = review()
            discarded.discard()
            assertFailsWith<IllegalArgumentException> { destination.applyMigrationImport(discarded, MigrationImportSelection(emptySet(), true)) }
            assertTrue(destination.credentials().isEmpty())
            assertTrue(destination.transactionHistory().isEmpty())
            assertEquals(firstCount + 4, counts().size)
            checkCredentialOverrides(factory, path, password, wire) { store ->
                config(persistence = WalletPersistence(credentialStore = store))
            }
            // Onboarding opens the importer before creating a new signing identity.
            val preview = review()
            val selection = MigrationImportSelection(preview.items.mapTo(mutableSetOf()) { it.id }, true)
            val saved = destination.applyMigrationImport(preview, selection)
            assertEquals(1, saved.items.count { it.disposition == MigrationDisposition.Restored })
            assertEquals(2, saved.items.count { it.disposition == MigrationDisposition.Pending })
            assertEquals(history, destination.transactionHistory())
            val portable = destination.reviewMigrationExport()
            val copy = Buffer()
            destination.exportMigration(portable, setOf(portable.items.single().id), password, copy)
            assertEquals(wire, authenticatedData(copy).nonDeviceBoundCredentials.single().credential)
            destination.close()
            destination = factory.open(destinationConfig)
            assertIs<SigningIdentityOperationResult.Active>(destination.signingIdentity.initialize())
            var restore = destination.pendingMigrationRestores().single()
            val pid = assertIs<MigrationReissuanceStep.VisitIssuer>(restore.nextReissuance())
            assertEquals("urn:eudi:pid:wal1874:test", pid.item.credentialType)
            assertEquals(fixture + "/service/pid", destination.beginMigrationIssuerVisit(restore.id, pid.item.id))
            destination.close()
            destination = factory.open(destinationConfig)
            // An ordinary incoming offer from this wallet's issuer visit binds before grant acceptance.
            val session = destination.startIssuance(offer("pid"))
            destination.close()
            destination = factory.open(destinationConfig)
            restore = destination.pendingMigrationRestores().single()
            val resumed = assertIs<MigrationReissuanceStep.ReviewOffer>(restore.nextReissuance()).session
            assertEquals(session.id, resumed.id)
            accept(resumed)
            val badge = assertIs<MigrationReissuanceStep.VisitIssuer>(restore.nextReissuance())
            assertEquals("urn:example:migration:staff", badge.item.credentialType)
            val declined = destination.submitMigrationOffer(restore.id, badge.item.id, offer("badge"))
            destination.cancelIssuance(declined.id)
            assertIs<MigrationReissuanceStep.VisitIssuer>(restore.nextReissuance())
            accept(destination.submitMigrationOffer(restore.id, badge.item.id, offer("badge")))
            assertIs<MigrationReissuanceStep.Complete>(restore.nextReissuance())
            val repeated = review()
            destination.applyMigrationImport(repeated, selection)
            assertTrue(destination.pendingMigrationRestores().isEmpty())
            assertEquals(listOf("pass", "badge", "pid", "pass", "pid", "badge"), counts().drop(firstCount))
            val all = destination.credentials().sortedBy { it.id }
            assertEquals(3, all.size)
            val firstPage = destination.credentialsPage(limit = 2)
            assertEquals(all.take(2), firstPage)
            assertEquals(all.drop(2), destination.credentialsPage(firstPage.last().id, 2))
            assertEquals(emptyList(), destination.credentialsPage(all.last().id, 1))
            assertFailsWith<IllegalArgumentException> { destination.credentialsPage(limit = 513) }
            val link = get("/presentation").jsonObject.getValue("request").jsonPrimitive.content
            val presentation = assertIs<PresentationPreviewResult.Ready>(destination.previewPresentation(link)).preview
            val match = presentation.credentialOptions.single()
            val beforeVerified = get("/counts").jsonObject.getValue("verified").jsonPrimitive.int
            val approval = destination.reviewPresentation(presentation.previewHandle, PresentationSelection(credentials = listOf(match.selection)))
            assertIs<PresentationResult.Transmitted.Succeeded>(destination.submitPresentation(approval))
            assertEquals(beforeVerified + 1, get("/counts").jsonObject.getValue("verified").jsonPrimitive.int)
            assertTrue(destination.deleteCredential(match.credential.id))
            val fullHistory = destination.transactionHistory()
            assertEquals(history, fullHistory.take(history.size))
            assertEquals("CredentialDeletion", fullHistory.last().getValue("transactionType").jsonPrimitive.content)
            assertTrue(fullHistory.drop(history.size).any { it["transactionType"] == JsonPrimitive("Presentation") })
            checkReportedPresentation(destination, password, ::get) {
                destination.close()
                factory.open(destinationConfig).also { destination = it }
            }
            val mixedOffer = offer("mixed")
            val mixed = assertIs<IssuanceSession.PreAuthorized>(destination.startIssuance(mixedOffer))
            val partial = assertIs<WalletIssuanceOutcome.Deferred>(mixed.accept(clientId = "wal1166-mixed", credentials =
                listOf("pid", "badge").map { IssuanceCredentialSelection(it, IssuanceHolders.NewKeys(1)) }))
            val savedFromMixedOffer = partial.storedCredentialIds.single()
            val pending = partial.credentials.single().id
            val retained = destination.historyPage("CredentialIssuance").entries.first()
            assertEquals(listOf(savedFromMixedOffer), retained.links.credentialIds)
            assertEquals(listOf(pending), retained.links.pendingIds)
            assertEquals(mapOf("pid" to 1, "badge" to 1), retained.facts?.selectedCopies)
            val requests = get("/counts").jsonObject.getValue("protocolRequests")
            destination.close()
            destination = factory.open(destinationConfig)
            assertEquals(retained, destination.historyEntry(retained.id))
            assertEquals("badge", destination.listDeferredIssuance().single { it.id == pending }.credentialConfigurationId)
            assertEquals(requests, get("/counts").jsonObject.getValue("protocolRequests"))
            // Respect the retry interval returned by this issuer before the explicit poll.
            kotlinx.coroutines.delay(requireNotNull(partial.credentials.single().intervalSeconds) * 1_000L)
            assertIs<WalletIssuanceOutcome.Stored>(destination.resumeDeferredIssuance(DeferredIssuanceId(pending)))
            val completed = assertNotNull(destination.historyEntry(retained.id))
            assertEquals(retained.time, completed.time)
            assertEquals(HistoryOutcome.Completed, completed.facts?.outcome)
            assertEquals(2, completed.links.credentialIds.distinct().size)
            assertTrue(savedFromMixedOffer in completed.links.credentialIds)
            assertTrue(completed.links.pendingIds.isEmpty())
            val firstEvent = destination.transactionHistoryPage(limit = 1).single()
            assertEquals(fullHistory.first(), firstEvent)
            assertEquals(destination.transactionHistory().drop(1), destination.transactionHistoryPage(firstEvent.getValue("transactionIdentifier").jsonPrimitive.content))
        } finally {
            password.fill(0.toChar())
            file.delete()
            source.deleteLocalData()
            destination.deleteLocalData()
        }
    }

    private suspend fun checkCredentialOverrides(
        factory: WalletFactory, path: Path, password: CharArray, wire: String,
        overrideConfig: (WalletCredentialStore) -> WalletConfiguration,
    ) {
        // Different presentations of the same signed credential ID require explicit conflict resolution.
        val alreadyStored = InMemoryCredentialStore()
        val limited = id.walt.credentials.CredentialParser.detectAndParse(wire.substringBefore('~') + "~").second
        alreadyStored.addCredential(StoredCredential("local-copy", limited))
        val conflictWallet = factory.open(overrideConfig(alreadyStored))
        try {
            val conflictReview = SystemFileSystem.source(path).buffered().use { conflictWallet.previewMigrationImport(it, password) }
            val valueId = conflictReview.items.single { it.action == MigrationAction.RestoreFromFile }.id
            val receipt = conflictWallet.applyMigrationImport(conflictReview, MigrationImportSelection(setOf(valueId), false))
            assertEquals(MigrationDisposition.Conflict, receipt.items.single { it.item.id == valueId }.disposition)
            assertEquals("local-copy", conflictWallet.credentials().single().id)
        } finally { conflictWallet.deleteLocalData() }
        // A host store can accept the write before a process failure. Reopen reconciles the staged ID.
        val backing = InMemoryCredentialStore()
        var hostWrites = 0
        var interruptDeletion = true
        val interrupted = object : WalletCredentialStore by backing {
            override suspend fun removeCredential(id: String): Boolean {
                val removed = backing.removeCredential(id)
                if (removed && interruptDeletion) {
                    interruptDeletion = false
                    throw IllegalStateException("Interrupted after override deletion")
                }
                return removed
            }

            override suspend fun addCredential(entry: StoredCredential) {
                backing.addCredential(entry)
                hostWrites++
                if (hostWrites == 1) throw IllegalStateException("Interrupted after host store write")
            }
        }
        val hostConfig = overrideConfig(interrupted)
        var hostWallet = factory.open(hostConfig)
        try {
            val hostReview = SystemFileSystem.source(path).buffered().use { hostWallet.previewMigrationImport(it, password) }
            val directId = hostReview.items.single { it.action == MigrationAction.RestoreFromFile }.id
            assertFailsWith<IllegalStateException> {
                hostWallet.applyMigrationImport(hostReview, MigrationImportSelection(setOf(directId), false))
            }
            hostWallet.close()
            hostWallet = factory.open(hostConfig)
            assertEquals(1, hostWallet.credentials().size)
            assertTrue(hostWallet.transactionHistory().isEmpty())
            assertEquals(1, hostWrites)
            val importedId = hostWallet.credentials().single().id
            assertFailsWith<IllegalStateException> { hostWallet.deleteCredential(importedId) }
            hostWallet.close()
            hostWallet = factory.open(hostConfig)
            assertTrue(hostWallet.credentials().isEmpty())
            assertEquals(1, hostWallet.transactionHistory().size)
        } finally { hostWallet.deleteLocalData() }
    }

    private suspend fun checkReportedPresentation(
        initial: Wallet, password: CharArray, get: (String) -> JsonElement, reopen: suspend () -> Wallet,
    ) {
        var destination = initial
        val auditRequest = get("/history/presentation").jsonObject
        val reviewRequest = assertIs<PresentationPreviewResult.Ready>(
            destination.previewPresentation(auditRequest.getValue("request").jsonPrimitive.content)).preview
        val reviewId = reviewRequest.previewHandle.historyEntryId
        val beforeConsent = assertNotNull(destination.historyEntry(reviewId))
        assertEquals(HistoryOutcome.Pending, beforeConsent.facts?.outcome)
        assertTrue(beforeConsent.facts?.disclosed.orEmpty().isEmpty())
        val auditApproval = destination.reviewPresentation(reviewRequest.previewHandle,
            PresentationSelection(listOf(reviewRequest.credentialOptions.single().selection), disclosures = emptyList()))
        assertIs<PresentationResult.Transmitted.Succeeded>(destination.submitPresentation(auditApproval))
        val auditEntry = destination.historyPage("Presentation").entries.first()
        assertEquals(reviewId, auditEntry.id)
        assertEquals(beforeConsent.time, auditEntry.time)
        val facts = assertNotNull(auditEntry.facts)
        val received = get("/history/result/" + auditRequest.getValue("state").jsonPrimitive.content)
            .jsonObject.getValue("fields").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(setOf("given_name", "family_name", "age_over_18"), received)
        assertEquals(received, facts.disclosed.map { it.path.single() }.toSet())
        assertTrue(facts.requested.any { it.path == listOf("birth_date") })
        assertFalse(facts.disclosed.any { it.path == listOf("birth_date") })
        assertEquals("Synthetic History Verifier", facts.relyingParty?.legalName)
        assertEquals("NTRAT-QA-1166", facts.relyingParty?.identifier)
        assertEquals("AT", facts.relyingParty?.memberState)
        destination = reopen()
        assertEquals(auditEntry, destination.historyEntry(auditEntry.id))
        val enrolledPublicKey = destination.enrollReceiptVerificationKey()
        val signed = destination.prepareHistoryReport(auditEntry.id)
        assertEquals(enrolledPublicKey, signed.verificationKey)
        destination.recordReportHandoff(requireNotNull(signed.reportId), cancelled = true)
        val exportedLog = Buffer()
        destination.exportTransactionLog(password, exportedLog)
        val decodedLog = Json.parseToJsonElement(MigrationDocument.read(exportedLog, password).decodeToString()).jsonArray
        assertTrue(decodedLog.any { it.jsonObject["transactionIdentifier"] == JsonPrimitive(auditEntry.id) })
        assertFalse(decodedLog.toString().contains("2000-01-01"))
        assertTrue(destination.purgeHistoryEntry(auditEntry.id))
        assertNull(destination.historyEntry(auditEntry.id))
        val afterPurge = Buffer()
        destination.exportTransactionLog(password, afterPurge)
        assertFalse(MigrationDocument.read(afterPurge, password).decodeToString().contains(auditEntry.id))
        val badRequest = get("/history/mismatched-client").jsonObject.getValue("request").jsonPrimitive.content
        assertFails { destination.previewPresentation(badRequest) }
        assertNull(destination.historyPage("Presentation").entries.first().facts?.relyingParty)
    }

}
