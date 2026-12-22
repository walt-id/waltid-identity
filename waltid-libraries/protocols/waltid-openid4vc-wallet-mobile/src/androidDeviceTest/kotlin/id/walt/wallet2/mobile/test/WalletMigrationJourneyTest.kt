package id.walt.wallet2.mobile.test

import androidx.test.platform.app.InstrumentationRegistry
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.wallet2.history.*
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.toStoredSoftwareKey
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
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

/** Platform wallet entry point, managed SQLCipher, ordinary OID4VCI sessions and direct-post verifier. */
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

    @Test fun encryptedHistoryKeepsItsCursorAndPurgeAcrossWalletReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = WalletConfiguration(walletId = "history-" + Uuid.random())
        val other = Wallet.open(context, WalletConfiguration(walletId = "history-other-" + Uuid.random()))
        val original = Wallet.open(context, config)
        try {
            val companion = Wallet.open(context, config)
            try {
                id.walt.wallet2.mobile.history.historyStoreConformance(
                    original.retainedHistory, companion.retainedHistory, other.retainedHistory,
                )
            } finally { companion.close() }
            assertEquals("synthetic-deletion", original.historyPage(type = "CredentialDeletion").entries.single().id)
            assertNull(original.historyEntry("synthetic-request"))
        } finally {
            original.deleteLocalData()
            other.deleteLocalData()
        }
    }

    @Test fun historyConsentStaleReviewsAndAtomicConflict() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun config() = WalletConfiguration(walletId = "migration-regression-" + Uuid.random())
        val firstConfig = config()
        var first = Wallet.open(context, firstConfig)
        val second = Wallet.open(context, config())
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
        try {
            val historyReview = first.previewMigrationImport(document(item), password)
            historyReview.restore(emptySet(), false)
            assertTrue(first.retainedHistory.portableHistory().isEmpty())
            for (invalid in listOf(
                JsonObject(item - "credentialDeletion"),
                JsonObject(item + ("time" to JsonPrimitive("yesterday"))),
                JsonObject(item + ("credentialDeletion" to buildJsonObject { put("credentialIdentifier", "urn:test") })),
                JsonObject(item + ("otherTransaction" to buildJsonObject { put("description", "different event") })),
            )) assertFailsWith<IllegalArgumentException> { first.previewMigrationImport(document(invalid), password) }
            val discarded = first.previewMigrationImport(document(item), password)
            val current = first.previewMigrationImport(document(item), password)
            assertFailsWith<IllegalArgumentException> { discarded.restore(emptySet(), true) }
            current.restore(emptySet(), true)
            assertEquals(listOf(item), first.retainedHistory.portableHistory())
            val conflict = first.previewMigrationImport(document(event("second", "Completed"), event("first", "NotCompleted")), password)
            assertFailsWith<IllegalArgumentException> { conflict.restore(emptySet(), true) }
            assertEquals(listOf(item), first.retainedHistory.portableHistory())
            val beforePurge = first.previewMigrationImport(document(item), password)
            val exportBeforePurge = first.reviewMigrationExport()
            first.purgeTransactionHistory()
            assertFailsWith<IllegalArgumentException> { beforePurge.restore(emptySet(), true) }
            val output = Buffer()
            assertFailsWith<IllegalArgumentException> { exportBeforePurge.export(emptySet(), password, output) }
            assertEquals(0L, output.size)
            assertEquals(0, first.reviewMigrationExport().historyCount)
            first.close()
            first = Wallet.open(context, firstConfig)
            val fresh = event("second", "Completed")
            repeat(2) { attempt ->
                val review = first.previewMigrationImport(document(item, fresh), password)
                val result = checkNotNull(review.restore(emptySet(), true).history)
                assertEquals(1 - attempt, result.added)
                assertEquals(attempt, result.alreadyPresent)
                assertEquals(1, result.suppressed)
            }
            val exported = Buffer()
            first.reviewMigrationExport().export(emptySet(), password, exported)
            val log = Json.decodeFromString<MigrationData>(MigrationDocument.read(exported, password).decodeToString()).transactionLog
            assertEquals(listOf(fresh), log)
            second.previewMigrationImport(document(item), password).restore(emptySet(), true)
            assertEquals(listOf(item), second.retainedHistory.portableHistory())
        } finally {
            password.fill(0.toChar()); first.deleteLocalData(); second.deleteLocalData()
        }
    }

    @Test fun moveToFreshWalletAndReissuePidFirst() = runBlocking {
        org.junit.Assume.assumeTrue("Run with the controlled migration issuer",
            InstrumentationRegistry.getArguments().getString("migrationFixture") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = "http://localhost:18740"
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
                   persistence: WalletPersistence = WalletPersistence()) = WalletConfiguration(walletId = id, persistence = persistence,
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
            presentation = PresentationConfiguration(verifierTrust),
            issuance = IssuanceConfiguration(migrationProfiles = trusted, developmentHttpOrigins = setOf(fixture)))
        val sourceConfig = config()
        val source = Wallet.open(context, sourceConfig)
        val destinationConfig = config()
        var destination = Wallet.open(context, destinationConfig)
        val file = File.createTempFile("migration-", ".jwe", context.cacheDir)
        val path = Path(file.absolutePath)
        val password = get("/interop").jsonObject.getValue("passphrase").jsonPrimitive.content.toCharArray()
        suspend fun review() = SystemFileSystem.source(path).buffered().use { destination.previewMigrationImport(it, password) }
        suspend fun accept(session: IssuanceSession): String = assertIs<WalletIssuanceOutcome.Stored>(
            assertIs<IssuanceSession.PreAuthorized>(session).accept(clientId = "wal1874-test")).credentialIds.single()
        fun counts() = get("/counts").jsonObject.getValue("issued").jsonArray.map { it.jsonPrimitive.content }
        suspend fun chooseSecondPass() {
            // The second signed pass must survive both independent selections byte-for-byte.
            val both = source.reviewMigrationExport()
            val passes = both.items.filter { it.action == MigrationAction.RestoreFromFile }
            assertEquals(listOf(1, 2), passes.map { it.reviewNumber })
            assertTrue(passes.all { it.validUntil != null })
            val secondOnly = Buffer()
            both.export(setOf(passes.last().id), password, secondOnly)
            val chosen = Json.decodeFromString<MigrationData>(MigrationDocument.read(secondOnly, password).decodeToString())
                .nonDeviceBoundCredentials.single()
            val bothFile = Buffer()
            both.export(passes.mapTo(mutableSetOf()) { it.id }, password, bothFile)
            val localProfiles = get("/profiles").jsonArray.map { profile ->
                val fields = profile.jsonObject
                val local = if (fields["credentialType"] == JsonPrimitive(passes.first().credentialType))
                    JsonObject(fields + ("credentialName" to JsonPrimitive("Local pass"))) else fields
                Json.decodeFromJsonElement<MigrationCredentialProfile>(local)
            }
            val isolated = Wallet.open(context, config(trusted = localProfiles))
            try {
                val choices = isolated.previewMigrationImport(bothFile, password)
                val second = choices.items.single { it.action == MigrationAction.RestoreFromFile && it.reviewNumber == 2 }
                assertEquals(passes.last().validUntil, second.validUntil)
                assertEquals("Local pass", second.credentialName)
                choices.restore(setOf(second.id), false)
                val metadata = checkNotNull(isolated.credentials().single().metadataJson)
                val display = Json.parseToJsonElement(metadata).jsonObject.getValue("credentialDisplay").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("Local pass"), display["name"])
                val saved = isolated.reviewMigrationExport()
                val single = Buffer()
                saved.export(setOf(saved.items.single().id), password, single)
                val roundTrip = Json.decodeFromString<MigrationData>(MigrationDocument.read(single, password).decodeToString())
                assertEquals(chosen, roundTrip.nonDeviceBoundCredentials.single())
            } finally { isolated.deleteLocalData() }
        }
        suspend fun recoverInterruptedHostDeliveries() {
            // A host store can accept the write before a process failure. Reopen reconciles the staged ID.
            val backing = InMemoryCredentialStore()
            var hostWrites = 0
            var interruptNext = true
            val interrupted = object : WalletCredentialStore by backing {
                override suspend fun addCredential(entry: StoredCredential) {
                    backing.addCredential(entry)
                    hostWrites++
                    if (interruptNext) {
                        interruptNext = false
                        error("Interrupted after host store write")
                    }
                }
            }
            val hostConfig = config(persistence = WalletPersistence(credentialStore = { interrupted }))
            var hostWallet = Wallet.open(context, hostConfig)
            try {
                val hostReview = SystemFileSystem.source(path).buffered().use { hostWallet.previewMigrationImport(it, password) }
                val directId = hostReview.items.single { it.action == MigrationAction.RestoreFromFile }.id
                assertFailsWith<IllegalStateException> {
                    hostReview.restore(setOf(directId), false)
                }
                hostWallet.close()
                hostWallet = Wallet.open(context, hostConfig)
                assertEquals(1, hostWallet.credentials().size)
                assertTrue(hostWallet.retainedHistory.portableHistory().isEmpty())
                assertEquals(1, hostWrites)
                val refs = SystemFileSystem.source(path).buffered().use { hostWallet.previewMigrationImport(it, password) }
                refs.restore(refs.items.filter { it.action == MigrationAction.RequestFromIssuer }.mapTo(mutableSetOf()) { it.id }, false)
                hostWallet.close()
                val noPid = config(hostConfig.walletId, profiles.filterNot { it.issuerType == MigrationIssuerType.PIDProvider },
                    hostConfig.persistence)
                hostWallet = Wallet.open(context, noPid)
                assertIs<SigningIdentityOperationResult.Active>(hostWallet.signingIdentity.initialize())
                val queue = hostWallet.pendingMigrationRestores().single()
                val blocked = assertIs<MigrationReissuanceStep.Unavailable>(queue.nextReissuance())
                assertTrue(blocked.canPostpone)
                val visit = assertIs<MigrationReissuanceStep.VisitIssuer>(queue.postponeUnavailable(blocked.item.id))
                assertEquals("urn:example:migration:staff", visit.item.credentialType)
                assertFailsWith<IllegalArgumentException> { queue.postponeUnavailable(blocked.item.id) }
                val originalId = backing.listCredentialsAsList().single().id
                val accepted = assertIs<IssuanceSession.PreAuthorized>(visit.reviewOffer(offer("badge")))
                interruptNext = true
                val failed = assertIs<WalletIssuanceOutcome.Failed>(accepted.accept(clientId = "wal1874-test"))
                val retry = DeferredIssuanceId(failed.deferredCredentials.single().id)
                val badgeId = backing.listCredentialsAsList().single { it.id != originalId }.id
                assertTrue(hostWallet.deleteCredential(badgeId))
                hostWallet.close()
                hostWallet = Wallet.open(context, hostConfig)
                assertEquals(listOf(badgeId), hostWallet.recentIssuanceResults(accepted.id).single().storedCredentialIds)
                assertIs<WalletIssuanceOutcome.Stored>(hostWallet.resumeDeferredIssuance(retry))
                assertNull(backing.getCredential(badgeId))
                val remaining = hostWallet.pendingMigrationRestores().single()
                val restoredPid = assertIs<MigrationReissuanceStep.VisitIssuer>(remaining.nextReissuance())
                assertEquals(blocked.item.id, restoredPid.item.id)
                assertEquals(1, remaining.items.size)
                assertEquals(2, hostWrites)
            } finally { hostWallet.deleteLocalData() }
        }
        try {
            assertIs<SigningIdentityOperationResult.Active>(source.signingIdentity.initialize())
            val firstCount = counts().size
            accept(source.startIssuance(offer("pass")))
            accept(source.startIssuance(offer("badge")))
            accept(source.startIssuance(offer("pid")))
            val removed = accept(source.startIssuance(offer("pass")))
            chooseSecondPass()
            assertTrue(source.deleteCredential(removed))
            val history = source.retainedHistory.portableHistory()
            assertEquals("CredentialDeletion", history.last().getValue("transactionType").jsonPrimitive.content)
            val legacy = Wallet.open(context, config(sourceConfig.walletId, trusted = emptyList()))
            try {
                val inventory = legacy.reviewMigrationExport()
                assertEquals(3, inventory.items.count { it.action == MigrationAction.Unavailable })
                val held = Buffer()
                inventory.export(emptySet(), password, held)
                val legacyReview = destination.previewMigrationImport(held, password)
                assertTrue(legacyReview.items.isEmpty())
                legacyReview.discard()
            } finally { legacy.close() }
            val export = source.reviewMigrationExport()
            assertEquals(3, export.items.size)
            val visitor = export.items.single { it.action == MigrationAction.RestoreFromFile }
            assertEquals("urn:example:migration:visitor", visitor.credentialType)
            assertEquals("Visitor pass", visitor.credentialName)
            val withoutValues = Buffer()
            export.export(emptySet(), password, withoutValues)
            val references = destination.previewMigrationImport(withoutValues, password)
            assertEquals(3, references.items.count { it.action == MigrationAction.RequestFromIssuer })
            references.discard()
            SystemFileSystem.sink(path).buffered().use { export.export(setOf(visitor.id), password, it) }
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
            assertFailsWith<IllegalArgumentException> { discarded.restore(emptySet(), true) }
            assertTrue(destination.credentials().isEmpty())
            assertTrue(destination.retainedHistory.portableHistory().isEmpty())
            assertEquals(firstCount + 4, counts().size)
            // Different presentations of the same signed credential ID require explicit conflict resolution.
            val alreadyStored = InMemoryCredentialStore()
            val limited = id.walt.credentials.CredentialParser.detectAndParse(wire.substringBefore('~') + "~").second
            alreadyStored.addCredential(StoredCredential("local-copy", limited))
            val conflictWallet = Wallet.open(context, config(persistence = WalletPersistence(credentialStore = { alreadyStored })))
            try {
                val conflictReview = SystemFileSystem.source(path).buffered().use { conflictWallet.previewMigrationImport(it, password) }
                val valueId = conflictReview.items.single { it.action == MigrationAction.RestoreFromFile }.id
                val receipt = conflictReview.restore(setOf(valueId), false)
                assertEquals(MigrationDisposition.Conflict, receipt.items.single { it.item.action == MigrationAction.RestoreFromFile }.disposition)
                assertEquals("local-copy", conflictWallet.credentials().single().id)
            } finally { conflictWallet.deleteLocalData() }
            recoverInterruptedHostDeliveries()
            // Onboarding opens the importer before creating a new signing identity.
            val preview = review()
            assertEquals(setOf("Visitor pass", "Test PID", "Staff badge"), preview.items.map { it.credentialName }.toSet())
            val selection = preview.items.mapTo(mutableSetOf()) { it.id }
            val saved = preview.restore(selection, true)
            assertEquals(1, saved.items.count { it.disposition == MigrationDisposition.Restored })
            assertEquals(2, saved.items.count { it.disposition == MigrationDisposition.Pending })
            assertEquals(history, destination.retainedHistory.portableHistory())
            val portable = destination.reviewMigrationExport()
            val copy = Buffer()
            portable.export(setOf(portable.items.single().id), password, copy)
            assertEquals(wire, authenticatedData(copy).nonDeviceBoundCredentials.single().credential)
            destination.close()
            destination = Wallet.open(context, destinationConfig)
            assertIs<SigningIdentityOperationResult.Active>(destination.signingIdentity.initialize())
            var restore = destination.pendingMigrationRestores().single()
            val pid = assertIs<MigrationReissuanceStep.VisitIssuer>(restore.nextReissuance())
            assertEquals("Test PID", pid.item.credentialName)
            assertEquals("urn:eudi:pid:wal1874:test", pid.item.credentialType)
            assertEquals(fixture + "/service/pid", pid.begin())
            destination.close()
            assertFailsWith<IllegalStateException> { pid.begin() }
            destination = Wallet.open(context, destinationConfig)
            // An ordinary incoming offer from this wallet's issuer visit binds before grant acceptance.
            val session = destination.startIssuance(offer("pid"))
            destination.close()
            destination = Wallet.open(context, destinationConfig)
            restore = destination.pendingMigrationRestores().single()
            val resumed = assertIs<MigrationReissuanceStep.ReviewOffer>(restore.nextReissuance()).session
            assertEquals(session.id, resumed.id)
            accept(resumed)
            val badge = assertIs<MigrationReissuanceStep.VisitIssuer>(restore.nextReissuance())
            assertEquals("urn:example:migration:staff", badge.item.credentialType)
            val declined = badge.reviewOffer(offer("badge"))
            destination.cancelIssuance(declined.id)
            assertIs<MigrationReissuanceStep.VisitIssuer>(restore.nextReissuance())
            val issuedBadge = accept(badge.reviewOffer(offer("badge")))
            assertTrue(destination.deleteCredential(issuedBadge))
            destination.close()
            destination = Wallet.open(context, destinationConfig)
            assertTrue(destination.pendingMigrationRestores().isEmpty())
            val repeated = review()
            assertFailsWith<IllegalArgumentException> { repeated.restore(selection, true) }
            val again = repeated.restore(repeated.items.mapTo(mutableSetOf()) { it.id }, true)
            assertEquals(1, again.items.count { it.disposition == MigrationDisposition.Skipped })
            assertEquals(2, again.items.count { it.disposition == MigrationDisposition.Reissued })
            assertTrue(destination.pendingMigrationRestores().isEmpty())
            assertEquals(listOf("pass", "badge", "pid", "pass", "badge", "pid", "badge"), counts().drop(firstCount))
            assertEquals(2, destination.credentials().size)
            val link = get("/presentation").jsonObject.getValue("request").jsonPrimitive.content
            val presentation = assertIs<PresentationPreviewResult.Ready>(destination.previewPresentation(link)).preview
            val match = presentation.credentialOptions.single()
            val beforeVerified = get("/counts").jsonObject.getValue("verified").jsonPrimitive.int
            val approval = destination.reviewPresentation(presentation.previewHandle, PresentationSelection(credentials = listOf(match.selection)))
            assertIs<PresentationResult.Acknowledged>(destination.submitPresentation(approval))
            assertEquals(beforeVerified + 1, get("/counts").jsonObject.getValue("verified").jsonPrimitive.int)
            assertTrue(destination.deleteCredential(match.credential.id))
            val fullHistory = destination.retainedHistory.portableHistory()
            assertEquals(history, fullHistory.take(history.size))
            assertEquals("CredentialDeletion", fullHistory.last().getValue("transactionType").jsonPrimitive.content)
            val localKinds = fullHistory.drop(history.size).map { it["walletHistoryKind"] }
            assertTrue(JsonPrimitive("Presentation") in localKinds)
            assertTrue(JsonPrimitive("CredentialReissuance") in localKinds)
            assertEquals(2, fullHistory.drop(history.size).count { it["transactionType"] == JsonPrimitive("CredentialDeletion") })
            val fresh = review()
            val pass = fresh.items.single { it.action == MigrationAction.RestoreFromFile }
            val restored = fresh.restore(setOf(pass.id), false)
            assertEquals(1, restored.items.count { it.disposition == MigrationDisposition.Restored })
            assertEquals(2, restored.items.count { it.disposition == MigrationDisposition.Skipped })
            assertEquals(2, destination.credentials().size)
            assertTrue(destination.pendingMigrationRestores().isEmpty())
            checkReportedPresentation(destination, password, ::get) {
                destination.close()
                Wallet.open(context, destinationConfig).also { destination = it }
            }
            for (eraseOffer in listOf(false, true)) {
                checkMixedIssuance(destination, offer("mixed"), ::get, eraseOffer) {
                    Wallet.open(context, destinationConfig).also { destination = it }
                }
            }
        } finally {
            password.fill(0.toChar())
            file.delete()
            source.deleteLocalData()
            destination.deleteLocalData()
        }
    }

    private suspend fun checkMixedIssuance(
        initial: Wallet, mixedOffer: IssuanceRequest, get: (String) -> JsonElement,
        eraseOffer: Boolean, reopen: suspend () -> Wallet,
    ) {
        var destination = initial
        val mixed = assertIs<IssuanceSession.PreAuthorized>(destination.startIssuance(mixedOffer))
        val partial = assertIs<WalletIssuanceOutcome.Deferred>(mixed.accept(clientId = "wal1166-mixed", credentials =
            listOf("pid", "badge").map { IssuanceCredentialSelection(it, IssuanceHolders.NewKeys(1)) }))
        val savedFromMixedOffer = partial.storedCredentialIds.single()
        val pending = partial.credentials.single().id
        suspend fun latestIssuance(): HistoryEntry {
            val id = destination.historyPage("CredentialIssuance", limit = 1).entries.single().id
            return assertNotNull(destination.historyEntry(id))
        }
        val retained = latestIssuance()
        assertEquals(listOf(savedFromMixedOffer), retained.links.credentialIds)
        assertEquals(listOf(pending), retained.links.pendingIds)
        assertEquals(mapOf("pid" to 1, "badge" to 1), retained.facts?.issuance?.selectedCopies)
        val requests = get("/counts").jsonObject.getValue("protocolRequests")
        destination.close()
        destination = reopen()
        assertEquals(retained, destination.historyEntry(retained.id))
        assertEquals("badge", destination.listDeferredIssuance().single { it.id == pending }.credentialConfigurationId)
        assertEquals(requests, get("/counts").jsonObject.getValue("protocolRequests"))
        if (eraseOffer) assertTrue(destination.purgeHistoryEntry(retained.id))
        // Respect the retry interval returned by this issuer before the explicit poll.
        kotlinx.coroutines.delay(requireNotNull(partial.credentials.single().intervalSeconds) * 1_000L)
        val delivered = assertIs<WalletIssuanceOutcome.Stored>(destination.resumeDeferredIssuance(DeferredIssuanceId(pending)))
        if (eraseOffer) {
            assertNull(destination.historyEntry(retained.id))
            val fresh = latestIssuance()
            assertEquals(delivered.credentialIds, fresh.links.credentialIds)
            assertFalse(savedFromMixedOffer in fresh.links.credentialIds)
            assertTrue(fresh.links.pendingIds.isEmpty())
            return
        }
        val completed = assertNotNull(destination.historyEntry(retained.id))
        assertEquals(retained.time, completed.time)
        assertEquals(HistoryOutcome.Completed, completed.facts?.outcome)
        assertEquals(2, completed.links.credentialIds.distinct().size)
        assertTrue(savedFromMixedOffer in completed.links.credentialIds)
        assertTrue(completed.links.pendingIds.isEmpty())
        assertEquals(completed.links.credentialIds.toSet(), destination.availableHistoryCredentialIds(completed.id))
        for (id in completed.links.credentialIds) assertNotNull(destination.historyCredential(completed.id, id))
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
        val priorPage = destination.historyPage()
        assertFailsWith<IllegalStateException> { destination.purgeHistoryEntry(reviewId) }
        assertFailsWith<IllegalStateException> { destination.purgeTransactionHistory() }
        assertEquals(priorPage, destination.historyPage())
        val auditApproval = destination.reviewPresentation(reviewRequest.previewHandle,
            PresentationSelection(listOf(reviewRequest.credentialOptions.single().selection), disclosures = emptyList()))
        assertIs<PresentationResult.Acknowledged>(destination.submitPresentation(auditApproval))
        assertEquals(reviewId, destination.historyPage("Presentation").entries.first().id)
        val auditEntry = assertNotNull(destination.historyEntry(reviewId))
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
        val enrolled = EncodedKey.Jwk(BinaryData(enrolledPublicKey.toString().encodeToByteArray()), privateMaterial = false)
            .toStoredSoftwareKey(KeyId("enrolled-receipt-key"), setOf(KeyUsage.VERIFY))
        val trusted = CryptoRuntime(defaultSoftwareKeyProviders()).restore(enrolled)
        val payload = WalletReceiptSigner.verify(signed.jws, trusted)
        assertEquals(auditEntry.id, payload.getValue("transactionIdentifier").jsonPrimitive.content)
        assertEquals(payload, Json.parseToJsonElement(signed.review().signedJson))
        val evidence = Json.decodeFromJsonElement(HistoryFacts.serializer(), payload.getValue("evidence"))
        assertEquals(received, evidence.disclosed.map { it.path.single() }.toSet())
        assertFalse("2000-01-01" in payload.toString())
        destination.recordReportHandoff(signed.reportId, ReportHandoff.Started)
        assertEquals(HistoryOutcome.HandoffStarted, destination.historyEntry(signed.reportId)?.facts?.outcome)
        destination.recordReportHandoff(signed.reportId, ReportHandoff.Cancelled)
        assertEquals(HistoryOutcome.Cancelled, destination.historyEntry(signed.reportId)?.facts?.outcome)
        val exportedLog = Buffer()
        destination.exportTransactionLog(password, exportedLog)
        val decodedLog = Json.parseToJsonElement(MigrationDocument.read(exportedLog, password).decodeToString()).jsonArray
        assertTrue(decodedLog.any { it.jsonObject["transactionIdentifier"] == JsonPrimitive(auditEntry.id) })
        assertFalse(decodedLog.toString().contains("2000-01-01"))
        assertTrue(destination.purgeHistoryEntry(auditEntry.id))
        destination = reopen()
        assertNull(destination.historyEntry(auditEntry.id))
        val transfer = buildJsonObject {
            put("transactionLog", decodedLog)
            putJsonArray("listOfCredentials") {}
            putJsonArray("nonDeviceBoundCredentials") {}
        }
        val file = Buffer()
        MigrationDocument.write(transfer.toString().encodeToByteArray(), password, file)
        val restore = destination.previewMigrationImport(file, password).restore(emptySet(), true)
        assertEquals(1, restore.history?.suppressed)
        assertEquals(0, restore.history?.added)
        assertNull(destination.historyEntry(auditEntry.id))
        assertEquals(HistoryOutcome.Cancelled, destination.historyEntry(signed.reportId)?.facts?.outcome)
        val afterPurge = Buffer()
        destination.exportTransactionLog(password, afterPurge)
        assertFalse(MigrationDocument.read(afterPurge, password).decodeToString().contains(auditEntry.id))
        val badRequest = get("/history/mismatched-client").jsonObject.getValue("request").jsonPrimitive.content
        assertFails { destination.previewPresentation(badRequest) }
        val failedId = destination.historyPage("Presentation").entries.first().id
        assertNull(assertNotNull(destination.historyEntry(failedId)).facts?.relyingParty)
    }

}
