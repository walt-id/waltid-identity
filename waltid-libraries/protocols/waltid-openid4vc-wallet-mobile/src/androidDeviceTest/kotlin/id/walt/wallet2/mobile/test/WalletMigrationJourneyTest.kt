package id.walt.wallet2.mobile.test

import androidx.test.platform.app.InstrumentationRegistry
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.*
import id.walt.wallet2.mobile.identity.*
import id.walt.wallet2.mobile.issuance.*
import id.walt.wallet2.mobile.migration.*
import id.walt.wallet2.mobile.presentation.*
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

    @Test fun moveToFreshWalletAndReissuePidFirst() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = "http://localhost:18740"
        fun get(path: String): JsonElement = URL(fixture + path).openConnection().apply {
            connectTimeout = 5000
            readTimeout = 5000
        }.getInputStream().bufferedReader().use { Json.parseToJsonElement(it.readText()) }
        fun offer(type: String) = IssuanceRequest(CredentialOfferInput.Uri(get("/offer/" + type).jsonObject.getValue("credentialOffer").jsonPrimitive.content))
        val profiles = Json.decodeFromJsonElement<List<MigrationCredentialProfile>>(get("/profiles"))
        fun config() = WalletConfiguration(walletId = "migration-" + Uuid.random(),
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
            issuance = IssuanceConfiguration(migrationProfiles = profiles))
        val factory = WalletFactory(context)
        val source = factory.open(config())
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
            val export = source.reviewMigrationExport()
            assertEquals(3, export.items.size)
            assertEquals(listOf(visitor), export.items.filter { it.action == MigrationAction.RestoreFromFile }.map { it.id })
            val withoutValues = Buffer()
            source.exportMigration(export, emptySet(), password, withoutValues)
            val references = destination.previewMigrationImport(withoutValues, password)
            assertEquals(3, references.items.count { it.action == MigrationAction.RequestFromIssuer })
            references.discard()
            SystemFileSystem.sink(path).buffered().use { source.exportMigration(export, setOf(visitor), password, it) }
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
            assertFailsWith<IllegalArgumentException> { destination.applyMigrationImport(discarded, MigrationImportSelection(emptySet(), true)) }
            assertTrue(destination.credentials().isEmpty())
            assertTrue(destination.transactionHistory().isEmpty())
            assertEquals(firstCount + 4, counts().size)
            // Onboarding opens the importer before creating a new signing identity.
            val preview = review()
            val selection = MigrationImportSelection(preview.items.mapTo(mutableSetOf()) { it.id }, true)
            val saved = destination.applyMigrationImport(preview, selection)
            assertEquals(1, saved.items.count { it.disposition == MigrationDisposition.Restored })
            assertEquals(2, saved.items.count { it.disposition == MigrationDisposition.Pending })
            assertEquals(history, destination.transactionHistory())
            destination.close()
            destination = factory.open(destinationConfig)
            assertIs<SigningIdentityOperationResult.Active>(destination.signingIdentity.initialize())
            var restore = destination.pendingMigrationRestores().single()
            val pid = assertIs<MigrationReissuanceStep.VisitIssuer>(restore.nextReissuance())
            assertEquals("urn:eudi:pid:wal1874:test", pid.item.credentialType)
            val session = destination.submitMigrationOffer(restore.id, pid.item.id, offer("pid"))
            destination.close()
            destination = factory.open(destinationConfig)
            restore = destination.pendingMigrationRestores().single()
            val resumed = assertIs<MigrationReissuanceStep.ReviewOffer>(restore.nextReissuance()).session
            assertEquals(session.id, resumed.id)
            accept(resumed)
            val badge = assertIs<MigrationReissuanceStep.VisitIssuer>(restore.nextReissuance())
            assertEquals("urn:example:migration:staff", badge.item.credentialType)
            accept(destination.submitMigrationOffer(restore.id, badge.item.id, offer("badge")))
            assertIs<MigrationReissuanceStep.Complete>(restore.nextReissuance())
            val repeated = review()
            destination.applyMigrationImport(repeated, selection)
            assertTrue(destination.pendingMigrationRestores().isEmpty())
            assertEquals(listOf("pass", "badge", "pid", "pass", "pid", "badge"), counts().drop(firstCount))
            assertEquals(3, destination.credentials().size)
            val link = get("/presentation").jsonObject.getValue("request").jsonPrimitive.content
            val presentation = assertIs<PresentationPreviewResult.Ready>(destination.previewPresentation(link)).preview
            val match = presentation.credentialOptions.single()
            val beforeVerified = get("/counts").jsonObject.getValue("verified").jsonPrimitive.int
            val approval = destination.reviewPresentation(presentation.previewHandle, PresentationSelection(credentials = listOf(match.selection)))
            assertIs<PresentationResult.Transmitted.Succeeded>(destination.submitPresentation(approval))
            assertEquals(beforeVerified + 1, get("/counts").jsonObject.getValue("verified").jsonPrimitive.int)
            assertTrue(destination.deleteCredential(match.credential.id))
            assertEquals(history.size + 1, destination.transactionHistory().size)
        } finally {
            password.fill(0.toChar())
            file.delete()
            source.deleteLocalData()
            destination.deleteLocalData()
        }
    }
}
