package id.walt.walletdemo.compose.android

import android.app.Instrumentation
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.provider.MediaStore
import androidx.core.content.IntentCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import id.walt.wallet2.history.HistoryOutcome
import id.walt.walletdemo.compose.logic.openAndroidDemoWallet
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URL
import java.util.UUID

/** Uses the real Android document picker and an encrypted file produced by the SDK journey. */
@RunWith(AndroidJUnit4::class)
class WalletMigrationUiTest {
    @Test fun onboardingConsentAndSettingsResume() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Use a disposable preview wallet with the controlled fixture",
            InstrumentationRegistry.getArguments().getString("migrationUi") == "true")
        val context = instrumentation.targetContext
        require(context.packageName == "id.walt.wallet.compose.test")
        val device = UiDevice.getInstance(instrumentation)
        val base = "http://localhost:18740/"
        val password = URL(base + "interop").openStream().bufferedReader().use {
            Json.parseToJsonElement(it.readText()).jsonObject.getValue("passphrase").jsonPrimitive.content
        }
        val filename = "wallet-qa-" + UUID.randomUUID() + ".jwe"
        val resolver = context.contentResolver
        val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
        }))
        fun tagged(id: String) = requireNotNull(WalletComposeE2EHelper.waitForResourceAfterScrolling(device, id, 15_000)) { "Missing " + id }
        fun chooseDocument(onboarding: Boolean = true) {
            if (onboarding) tagged("wallet.onboardingImport").click()
            tagged("wallet.migrationImport").click()
            var document = device.wait(Until.findObject(By.text(filename)), 4_000)
            if (document == null) {
                val roots = device.findObject(By.desc("Show roots")) ?: device.findObject(By.desc("Show navigation drawer"))
                roots?.click()
                device.wait(Until.findObject(By.text("Downloads")), 4_000)?.click()
                document = device.wait(Until.findObject(By.text(filename)), 10_000)
            }
            requireNotNull(document) { "Synthetic document missing from Files" }.click()
        }
        fun unlock(pass: String) {
            tagged("wallet.migrationPassword").text = pass
            tagged("wallet.migrationUnlock").click()
        }
        fun visitorRow() = tagged("wallet.migrationItem.urn:example:migration:visitor")
        try {
            requireNotNull(resolver.openOutputStream(uri)).use { out -> URL(base + "interop/kotlin").openStream().use { it.copyTo(out) } }
            WalletComposeE2EHelper.launchAndUnlock(context, device, initializeSigningIdentity = false)
            WalletComposeE2EHelper.continueWithPinOnly(device)
            chooseDocument()
            unlock("incorrect test entry")
            assertNotNull(device.wait(Until.findObject(By.textContains("Check the passphrase")), 12_000))
            unlock(password)
            visitorRow().click()
            WalletGalleryEvidence.capture(device, "android-migration-authenticated-review")
            device.pressBack()
            assertTrue(device.wait(Until.hasObject(By.textContains("Choose an encrypted file")), 10_000))
            chooseDocument()
            unlock(password)
            // The fixed footer can appear before the review body reaches the accessibility tree.
            visitorRow()
            assertFalse(tagged("wallet.migrationApply").isEnabled)
            WalletComposeE2EHelper.assertTextContainingVisibleAfterScrolling(
                device, "already in this wallet", "Import review must explain how duplicates are handled"
            )
            WalletComposeE2EHelper.assertTextVisibleAfterScrolling(
                device, listOf("Visitor pass"), "Import review must show the local credential name"
            )
            visitorRow().click()
            tagged("wallet.migrationItem.urn:eudi:pid:wal1874:test").click()
            tagged("wallet.migrationItem.urn:example:migration:staff").click()
            tagged("wallet.migrationHistory").click()
            tagged("wallet.migrationApply").click()
            assertNotNull(device.wait(Until.findObject(By.text("Restored")), 15_000))
            val reissueNote = By.textContains("ask the issuer for a replacement")
            assertFalse(device.hasObject(reissueNote))
            WalletGalleryEvidence.capture(device, "android-migration-local-result")
            device.pressBack()
            assertTrue(device.wait(Until.hasObject(By.textContains("1 restored · 2 awaiting reissuance")), 10_000))
            tagged("wallet.keySetupEdit.Provider").click()
            tagged("wallet.provider.none").click()
            tagged("wallet.provider.continue").click()
            WalletComposeE2EHelper.awaitWalletReady(device)
            assertTrue(device.wait(Until.hasObject(By.text("Visitor pass")), 10_000))
            tagged("wallet.settingsButton").click()
            tagged("wallet.settingsMigration").click()
            assertTrue(tagged("wallet.migrationExport").isEnabled)
            assertTrue(tagged("wallet.migrationImport").isEnabled)
            fun fixture(path: String) = URL(base + path).openStream().bufferedReader().use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
            fun counts() = fixture("counts").getValue("issued").jsonArray.map { it.jsonPrimitive.content }
            fun pending() = requireNotNull(device.wait(Until.findObject(By.text("Pending issuer requests")), 15_000)).click()
            fun settings() {
                tagged("wallet.settingsButton").click()
                tagged("wallet.settingsMigration").click()
            }
            val before = counts().size
            for (type in listOf("pid", "badge")) {
                pending()
                requireNotNull(device.wait(Until.findObject(By.text("Visit issuer")), 10_000)).click()
                assertTrue("Waiting for the " + type + " issuer browser",
                    device.wait(Until.gone(By.pkg(context.packageName)), 15_000))
                val offer = fixture("offer/" + type).getValue("credentialOffer").jsonPrimitive.content
                WalletComposeE2EHelper.sendDeepLink(context, offer)
                val accept = WalletComposeE2EHelper.waitForResource(device, "wallet.offerAcceptButton", 30_000)
                requireNotNull(accept) { "Missing " + type + " review in " + device.currentPackageName + ": " +
                    device.findObjects(By.res(java.util.regex.Pattern.compile("wallet[.].+"))).map { it.resourceName } }.click()
                requireNotNull(WalletComposeE2EHelper.waitForResource(device, "issuance-done", 90_000)).click()
                // Reopen the wallet from the issuer task and resume its durable queue.
                WalletComposeE2EHelper.launch(context)
                val deadline = android.os.SystemClock.elapsedRealtime() + 30_000
                while (!device.hasObject(By.res("wallet.pinInput")) && !device.hasObject(By.res("wallet.settingsButton"))
                    && android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(200)
                if (device.hasObject(By.res("wallet.pinInput"))) WalletComposeE2EHelper.unlock(device)
                settings()
            }
            assertEquals(listOf("pid", "badge"), counts().drop(before))
            chooseDocument(onboarding = false)
            unlock(password)
            for (id in listOf("urn:example:migration:visitor", "urn:eudi:pid:wal1874:test", "urn:example:migration:staff")) tagged("wallet.migrationItem." + id).click()
            tagged("wallet.migrationApply").click()
            assertNotNull(device.wait(Until.findObject(By.text("Restore complete")), 10_000))
            assertEquals(2, device.findObjects(By.text("Reissued")).size)
            assertEquals(1, device.findObjects(reissueNote).size)
            assertEquals(listOf("pid", "badge"), counts().drop(before))
            val verified = fixture("counts").getValue("verified").jsonPrimitive.int
            WalletComposeE2EHelper.sendDeepLink(context, fixture("presentation").getValue("request").jsonPrimitive.content)
            tagged("wallet.presentationSubmitButton").click()
            val deadline = android.os.SystemClock.elapsedRealtime() + 30_000
            while (fixture("counts").getValue("verified").jsonPrimitive.int == verified &&
                android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(200)
            assertEquals(verified + 1, fixture("counts").getValue("verified").jsonPrimitive.int)

            // The reissued PID can now answer a signed request. Withhold the optional birth date.
            WalletComposeE2EHelper.launch(context)
            if (device.wait(Until.hasObject(By.res("wallet.pinInput")), 3_000)) WalletComposeE2EHelper.unlock(device)
            val request = fixture("history/presentation")
            WalletComposeE2EHelper.sendDeepLink(context, request.getValue("request").jsonPrimitive.content)
            tagged("wallet.presentationSubmitButton")
            val birthDate = java.util.regex.Pattern.compile("wallet[.]presentationDisclosureToggle[.].*birth_date.*")
            val optional = By.res(birthDate).checkable(true).enabled(true)
            with(WalletComposeE2EHelper) {
                while (!device.hasObject(optional) && device.scrollDown()) { /* reveal optional claims */ }
            }
            // The accessibility tree includes controls behind the fixed review footer.
            val tag = requireNotNull(device.wait(Until.findObject(optional), 5_000)).resourceName
            if (tagged(tag).isChecked) WalletComposeE2EHelper.clickByTag(device, tag)
            assertTrue("Birth date was not withheld",
                device.wait(Until.hasObject(By.res(tag).checkable(true).checked(false)), 5_000))
            WalletGalleryEvidence.capture(device, "android-history-share-consent")
            tagged("wallet.presentationSubmitButton").click()
            val result = "history/result/" + request.getValue("state").jsonPrimitive.content
            val timeout = android.os.SystemClock.elapsedRealtime() + 30_000
            var received: List<String>
            do {
                android.os.SystemClock.sleep(250)
                received = fixture(result)["fields"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
            } while (received.isEmpty() && android.os.SystemClock.elapsedRealtime() < timeout)
            assertEquals(setOf("age_over_18", "given_name", "family_name"), received.toSet())

            val historyRow = By.res(java.util.regex.Pattern.compile("history[.]row[.].+"))
            fun openHistory() {
                WalletComposeE2EHelper.relaunchAndUnlock(context, device)
                tagged("wallet.transactionHistory").click()
                assertTrue(device.wait(Until.hasObject(historyRow), 10_000))
            }
            fun firstTransaction(filter: String): UiObject2 {
                tagged("history.filter").click()
                requireNotNull(device.wait(Until.findObject(By.text(filter)), 5_000)).click()
                return requireNotNull(device.wait(Until.findObject(historyRow), 10_000))
            }
            openHistory()
            val shared = requireNotNull(device.wait(Until.findObject(By.textContains("Shared identity details")), 10_000))
            WalletGalleryEvidence.capture(device, "android-history-list")
            shared.click()
            assertTrue(device.wait(Until.hasObject(By.textContains("Synthetic History Verifier")), 10_000))
            val cards = By.res(java.util.regex.Pattern.compile("history[.]card[.].+"))
            val linked = requireNotNull(device.wait(Until.findObject(cards), 10_000)).resourceName
            assertTrue(device.hasObject(By.textContains("Test PID")))
            assertFalse(device.hasObject(By.textContains("urn:eudi:pid:wal1874:test")))
            WalletGalleryEvidence.capture(device, "android-history-sharing")
            tagged(linked).click()
            tagged("history.credential." + linked.removePrefix("history.card."))
            tagged("history.back").click()
            tagged(linked)
            tagged("history.prepareReport").click()
            tagged("history.signedData").click()
            assertFalse(device.hasObject(By.res("history.back")))
            assertFalse(device.hasObject(By.res("history.delete")))
            assertFalse(device.hasObject(cards))
            WalletGalleryEvidence.capture(device, "android-history-report")
            with(WalletComposeE2EHelper) { device.scrollDown() }
            fun storedReport() = runBlocking {
                val wallet = openAndroidDemoWallet(context, demoWalletConfig()).wallet
                try { wallet.historyPage(type = "DPAReport").entries.single() } finally { wallet.close() }
            }
            val attempts = mutableListOf<String>()
            val chooser = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                    if (intent.action == Intent.ACTION_CHOOSER) {
                        val send = requireNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java))
                        attempts += requireNotNull(send.getStringExtra(Intent.EXTRA_TEXT))
                        if (attempts.size == 1) throw ActivityNotFoundException()
                    }
                    return null
                }
            }
            instrumentation.addMonitor(chooser)
            try {
                tagged("history.shareReceipt").click()
                assertTrue(device.wait(Until.hasObject(By.textContains("Couldn’t share the receipt")), 5_000))
                assertEquals(HistoryOutcome.Prepared, storedReport().outcome)
                tagged("history.shareReceipt").click()
                assertTrue(device.wait(Until.gone(By.res("history.shareReceipt")), 5_000))
                assertTrue(attempts.size == 2 && attempts.first() == attempts.last())
                device.pressBack()
            } finally {
                instrumentation.removeMonitor(chooser)
            }
            assertTrue(device.wait(Until.hasObject(By.text("I cancelled sharing")), 5_000))
            tagged("history.cancelReport").click()
            tagged("history.prepareReport")
            tagged("history.back").click()
            assertTrue(device.wait(Until.hasObject(By.textContains("Report cancelled")), 10_000))
            WalletGalleryEvidence.capture(device, "android-history-return")
            assertEquals(HistoryOutcome.Cancelled, storedReport().outcome)
            firstTransaction("Sharing")
            WalletGalleryEvidence.capture(device, "android-history-filtered")
            requireNotNull(device.wait(Until.findObject(By.textContains("Shared identity details")), 10_000)).click()
            tagged("history.delete").click()
            assertTrue(device.wait(Until.hasObject(By.text("Delete this entry?")), 5_000))
            requireNotNull(device.findObject(By.text("Delete entry"))).click()
            assertTrue(device.wait(Until.gone(By.textContains("Synthetic History Verifier")), 10_000))

            tagged("history.close").click()
            tagged("wallet.transactionHistory")

            // Complete the deferred copy from a restored event without replaying issuance.
            WalletComposeE2EHelper.sendDeepLink(context, fixture("offer/mixed").getValue("credentialOffer").jsonPrimitive.content)
            tagged("wallet.offerAcceptButton")
            WalletGalleryEvidence.capture(device, "android-history-offer")
            tagged("wallet.offerAcceptButton").click()
            requireNotNull(WalletComposeE2EHelper.waitForResource(device, "issuance-done", 90_000)).click()
            fun requests() = fixture("counts").getValue("protocolRequests").jsonObject
            val beforeMixed = requests()
            openHistory()
            val issuance = firstTransaction("Issuance")
            val mixedId = issuance.resourceName
            issuance.click()
            val pendingId = By.res(java.util.regex.Pattern.compile("history[.]pending[.].+"))
            val resume = By.res(java.util.regex.Pattern.compile("issuance-resume-.+"))
            val pending = requireNotNull(device.wait(Until.findObject(pendingId), 10_000))
            assertTrue(device.wait(Until.hasObject(cards), 10_000))
            for (name in listOf("Migration Test Issuer", "Test PID", "Staff badge")) {
                assertTrue(name, device.hasObject(By.textContains(name)))
            }
            WalletGalleryEvidence.capture(device, "android-history-pending")
            pending.click()
            val action = requireNotNull(device.wait(Until.findObject(resume), 10_000))
            assertEquals(beforeMixed, requests())
            action.click()
            assertTrue(device.wait(Until.gone(resume), 15_000))
            assertTrue(device.wait(Until.hasObject(cards), 10_000))
            assertTrue(device.wait(Until.gone(pendingId), 10_000))
            assertEquals(beforeMixed.getValue("/deferred").jsonPrimitive.int + 1, requests().getValue("/deferred").jsonPrimitive.int)
            WalletComposeE2EHelper.launchAndUnlock(context, device, initializeSigningIdentity = false)
            assertTrue(device.wait(Until.hasObject(cards), 15_000))
            assertEquals(2, device.findObjects(cards).size)
            assertFalse(device.hasObject(pendingId))
            WalletGalleryEvidence.capture(device, "android-history-saved")
            device.pressBack()
            tagged(mixedId)
        } finally { resolver.delete(uri, null, null) }
    }
}
