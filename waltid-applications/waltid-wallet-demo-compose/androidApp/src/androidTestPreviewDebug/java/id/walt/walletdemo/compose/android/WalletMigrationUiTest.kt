package id.walt.walletdemo.compose.android

import android.content.ContentValues
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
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
        try {
            requireNotNull(resolver.openOutputStream(uri)).use { out -> URL(base + "interop/kotlin").openStream().use { it.copyTo(out) } }
            WalletComposeE2EHelper.launchAndUnlock(context, device, initializeSigningIdentity = false)
            WalletComposeE2EHelper.continueWithPinOnly(device)
            chooseDocument()
            unlock("incorrect test entry")
            assertNotNull(device.wait(Until.findObject(By.textContains("Check the passphrase")), 12_000))
            unlock(password)
            tagged("wallet.migrationItem.urn:example:migration:visitor").click()
            WalletGalleryEvidence.capture(device, "android-migration-authenticated-review")
            device.pressBack()
            assertTrue(device.wait(Until.hasObject(By.textContains("Choose an encrypted file")), 10_000))
            chooseDocument()
            unlock(password)
            assertFalse(tagged("wallet.migrationApply").isEnabled)
            WalletComposeE2EHelper.assertTextContainingVisibleAfterScrolling(
                device, "already in this wallet", "Import review must explain how duplicates are handled"
            )
            WalletComposeE2EHelper.assertTextVisibleAfterScrolling(
                device, listOf("Visitor pass"), "Import review must show the local credential name"
            )
            tagged("wallet.migrationItem.urn:example:migration:visitor").click()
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
        } finally { resolver.delete(uri, null, null) }
    }
}
