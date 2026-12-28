package id.walt.wallet2.mobile.test

import androidx.test.platform.app.InstrumentationRegistry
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
            assertTrue(first.transactionHistory().isEmpty())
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
            assertEquals(listOf(item), first.transactionHistory())
            val conflict = first.previewMigrationImport(document(event("second", "Completed"), event("first", "NotCompleted")), password)
            assertFailsWith<IllegalArgumentException> { conflict.restore(emptySet(), true) }
            assertEquals(listOf(item), first.transactionHistory())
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
            assertEquals(listOf(item), second.transactionHistory())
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
        fun config(id: String = "migration-" + Uuid.random(), trusted: List<MigrationCredentialProfile> = profiles,
                   persistence: WalletPersistence = WalletPersistence()) = WalletConfiguration(walletId = id, persistence = persistence,
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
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
                assertTrue(hostWallet.transactionHistory().isEmpty())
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
            val history = source.transactionHistory()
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
                assertEquals(1, swiftReview.historyCount)
                swiftReview.discard()
            }
            SystemFileSystem.source(path).buffered().use { input ->
                assertFailsWith<IllegalArgumentException> { destination.previewMigrationImport(input, "wrong".toCharArray()) }
            }
            val discarded = review()
            discarded.discard()
            assertFailsWith<IllegalArgumentException> { discarded.restore(emptySet(), true) }
            assertTrue(destination.credentials().isEmpty())
            assertTrue(destination.transactionHistory().isEmpty())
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
            assertEquals(history, destination.transactionHistory())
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
            assertEquals(history.size + 2, destination.transactionHistory().size)
            val fresh = review()
            val pass = fresh.items.single { it.action == MigrationAction.RestoreFromFile }
            val restored = fresh.restore(setOf(pass.id), false)
            assertEquals(1, restored.items.count { it.disposition == MigrationDisposition.Restored })
            assertEquals(2, restored.items.count { it.disposition == MigrationDisposition.Skipped })
            assertEquals(2, destination.credentials().size)
            assertTrue(destination.pendingMigrationRestores().isEmpty())
        } finally {
            password.fill(0.toChar())
            file.delete()
            source.deleteLocalData()
            destination.deleteLocalData()
        }
    }
}
