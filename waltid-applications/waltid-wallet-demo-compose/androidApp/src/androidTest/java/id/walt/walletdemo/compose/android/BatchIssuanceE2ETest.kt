package id.walt.walletdemo.compose.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.UiDevice
import id.walt.mobile.test.EnterpriseMobileTest
import id.walt.mobile.test.backend.EnterpriseMobileFixtureClient
import id.walt.mobile.test.backend.EnterpriseMobilePlatform
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.assertResourceTextEquals
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.assertResourceVisibleAfterScrolling
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.clickByTag
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.credentialCardTags
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.launchAndUnlock
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.latestStatus
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.relaunchAndUnlock
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.sendDeepLink
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.waitForResource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Real issuer and wallet acceptance; requires the coordinated Enterprise mobile fixture. */
@RunWith(AndroidJUnit4::class)
@EnterpriseMobileTest
class BatchIssuanceE2ETest {
    @org.junit.After
    fun cleanUp() {
        testIssuerOrigin = null
        // History survives Activity relaunch. Unwind a failed test's technical, card and
        // issuance pages before the next test unlocks the same wallet.
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        for (depth in 1..3) {
            if (!device.hasObject(By.res("history.back"))) break
            device.pressBack()
            device.waitForIdle()
        }
        if (device.hasObject(By.res("history.close"))) clickByTag(device, "history.close")
    }

    @Test
    fun explicitCopiesSurviveActivityRelaunch() = runBlocking {
        val fixtureUrl = requireNotNull(InstrumentationRegistry.getArguments()
            .getString("enterprise_fixture_base_url")?.takeIf { it.isNotBlank() }) {
            "Run enterpriseAndroidMobileIntegrationTest or supply enterprise_fixture_base_url"
        }
        useEnterpriseTestIssuer()
        val fixture = EnterpriseMobileFixtureClient(fixtureUrl)
        val scenario = fixture.scenarios().first { it.id == "enterprise-mdl" }
        val offer = fixture.createOffer(scenario, EnterpriseMobilePlatform.ANDROID)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        launchAndUnlock(context, device)
        val previousIds = device.credentialCardTags()


        sendDeepLink(context, offer.offerUrl)
        assertNotNull("Offer review missing: ${latestStatus(device)}",
            waitForResource(device, "wallet.offerAcceptButton", 60_000))
        val configurationId = "org.iso.18013.5.1.mDL"
        assertResourceVisibleAfterScrolling(device, "issuance-copies-$configurationId", "Copy selection missing", 10_000)
        assertResourceTextEquals(device, "issuance-copies-$configurationId", "Copies: 1", 10_000,
            "Advertised batch support must not request extra copies")
        clickByTag(device, "issuance-more-$configurationId")
        assertResourceTextEquals(device, "issuance-copies-$configurationId", "Copies: 2", 10_000,
            "Explicit copy selection was not applied")
        screenshot(device, "batch-review")
        clickByTag(device, "wallet.offerAcceptButton")
        assertNotNull("Batch receipt missing: ${latestStatus(device)}",
            waitForResource(device, "issuance-done", 90_000))
        clickByTag(device, "issuance-done")
        val receivedIds = device.credentialCardTags() - previousIds
        assertEquals("Expected two distinct stored credential cards", 2, receivedIds.size)
        screenshot(device, "batch-stored")

        relaunchAndUnlock(context, device)
        assertTrue("Stored credentials missing after Activity relaunch", device.credentialCardTags().containsAll(receivedIds))
        screenshot(device, "batch-relaunched")
        clickByTag(device, "wallet.transactionHistory")
        clickByTag(device, "history.filter")
        requireNotNull(device.wait(Until.findObject(By.text("Issuance")), 10_000)).click()
        val rows = By.res(java.util.regex.Pattern.compile("history[.]row[.].+"))
        val entry = device.wait(Until.findObject(rows), 15_000)
        assertNotNull("Retained issuance missing", entry)
        entry.click()
        assertResourceVisibleAfterScrolling(device, "history.details", "Issuance detail did not open", 10_000)
        screenshot(device, "history-issuance")
        val cardIds = receivedIds.map { it.removePrefix("wallet.credentialCard.") }
        for (card in cardIds) {
            val credentialPage = "history.credential.$card"
            val technicalPage = "history.technical.$card"
            clickByTag(device, "history.card." + card)
            assertNotNull("Wrong credential opened", waitForResource(device, credentialPage, 10_000))
            clickByTag(device, "credential-technical-details")
            assertNotNull("Technical details missing for selected card", waitForResource(device, technicalPage, 10_000))
            if (card == cardIds.first()) {
                launchAndUnlock(context, device, initializeSigningIdentity = false)
                assertNotNull("Unlock did not restore the original card's technical details",
                    waitForResource(device, technicalPage, 15_000))
            }
            device.pressBack()
            assertNotNull("Back did not restore the selected card", waitForResource(device, credentialPage, 10_000))
            device.pressBack()
            assertResourceVisibleAfterScrolling(device, "history.card." + card, "Back did not restore issuance", 10_000)
        }
        device.pressBack()
        assertNotNull("Back did not restore filtered history", waitForResource(device, "history.filter", 10_000))
        screenshot(device, "history-list")
        clickByTag(device, "history.close")
        assertNotNull("Clock missing on return", waitForResource(device, "wallet.transactionHistory", 10_000))
    }

    @Test
    fun homeClockOpensHistoryWithNearbyAvailable() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        launchAndUnlock(instrumentation.targetContext, device)
        val clock = requireNotNull(waitForResource(device, "wallet.transactionHistory", 10_000))
        val nearby = requireNotNull(waitForResource(device, "wallet.proximityStartButton", 10_000))
        val settings = requireNotNull(waitForResource(device, "wallet.settingsButton", 10_000))
        assertEquals("Transaction history", clock.contentDescription)
        assertTrue(nearby.visibleBounds.right <= clock.visibleBounds.left)
        assertTrue(clock.visibleBounds.right <= settings.visibleBounds.left)
        screenshot(device, "home-history-clock")
        clock.click()
        assertNotNull("The Home clock must open the full list directly", waitForResource(device, "history.filter", 10_000))
        clickByTag(device, "history.close")
        assertNotNull("History must return to Home", waitForResource(device, "wallet.transactionHistory", 10_000))
    }

    private fun screenshot(device: UiDevice, name: String) {
        val root = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
            ?: InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        val directory = File(root, "batch-evidence")
        check(directory.isDirectory || directory.mkdirs())
        assertTrue("Screenshot capture failed", device.takeScreenshot(File(directory, "$name.png")))
    }
}

internal fun useEnterpriseTestIssuer() {
    val port = InstrumentationRegistry.getArguments().getString("enterprise_issuance_ports")?.toInt() ?: 33334
    testIssuerOrigin = "http://127.0.0.1:$port"
}
