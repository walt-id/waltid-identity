package id.walt.walletdemo.compose.android

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import id.walt.mobile.test.backend.EnterpriseMobileFixtureClient
import id.walt.mobile.test.backend.EnterpriseMobilePlatform
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.clickByTag
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.credentialCardTags
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.foregroundWindowSnapshot
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.latestStatus
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.setTextByTag
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.waitForResource
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WalletProviderJourneyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    private lateinit var fixture: EnterpriseMobileFixtureClient

    @Before
    fun connect() {
        val address = InstrumentationRegistry.getArguments().getString("enterprise_fixture_base_url")
        assumeNotNull(address)
        useEnterpriseTestIssuer()
        fixture = EnterpriseMobileFixtureClient(requireNotNull(address))
    }

    @After
    fun clearTestIssuer() {
        testIssuerOrigin = null
    }

    private fun offer(scenarioId: String = "enterprise-mdl-wallet-provider") = runBlocking {
        val scenario = fixture.scenarios().single { it.id == scenarioId }
        fixture.createOffer(scenario, EnterpriseMobilePlatform.ANDROID).offerUrl
    }

    // Run each entry point in a fresh instrumentation process. See mobile-e2e-fixtures/README.md.
    @Test
    fun chooseCustomProvider() {
        WalletComposeE2EHelper.launch(context)
        val provider = runBlocking { fixture.walletProvider(EnterpriseMobilePlatform.ANDROID) }
        WalletComposeE2EHelper.unlock(device, initializeSigningIdentity = false)
        requireNotNull(waitForResource(device, "wallet.keySetupEdit.Provider", 60_000)).click()
        requireNotNull(waitForResource(device, "wallet.provider.add", 15_000))
        capture("picker")
        clickByTag(device, "wallet.provider.add")
        requireNotNull(waitForResource(device, "wallet.provider.name", 10_000))
        capture("custom")
        device.pressBack()
        requireNotNull(waitForResource(device, "wallet.provider.add", 10_000))
        clickByTag(device, "wallet.provider.add")
        setTextByTag(device, "wallet.provider.name", "Demo Wallet Provider")
        setTextByTag(device, "wallet.provider.origin", provider.baseUrl)
        setTextByTag(device, "wallet.provider.service", provider.servicePath)
        setTextByTag(device, "wallet.provider.session", "invalid-test-session")
        WalletComposeE2EHelper.dismissKeyboard(device)
        clickByTag(device, "wallet.provider.saveCustom")
        requireNotNull(waitForResource(device, "wallet.keySetupEdit.Provider", 10_000))
        requireNotNull(device.wait(Until.findObject(By.text("Demo Wallet Provider")), 10_000))
        check(device.wait(Until.gone(By.res("wallet.provider.saveCustom")), 5_000))
        capture("selected")
        WalletComposeE2EHelper.awaitWalletReady(device)
        WalletComposeE2EHelper.sendDeepLink(context, offer())
        clickAccept()
        assertTrue(device.wait(Until.hasObject(By.textContains("Refresh the provider session")), 30_000))
        capture("rejected")
        WalletComposeE2EHelper.relaunchAndUnlock(context, device)
        assertEquals(0, device.credentialCardTags().size)
        clickByTag(device, "wallet.settingsButton")
        clickByTag(device, "wallet.settings.provider")
        requireNotNull(waitForResource(device, "wallet.provider.saveSession", 10_000))
        capture("settings")
        setTextByTag(device, "wallet.provider.session", provider.session)
        WalletComposeE2EHelper.dismissKeyboard(device)
        clickByTag(device, "wallet.provider.saveSession")
        assertTrue(device.wait(Until.hasObject(By.text("Session settings updated.")), 10_000))
    }

    @Test
    fun coldOfferUsesSavedProvider() {
        WalletComposeE2EHelper.enableLoopbackFixtures()
        WalletComposeE2EHelper.sendDeepLink(context, offer())
        WalletComposeE2EHelper.unlock(device, initializeSigningIdentity = false)
        clickAccept()
        assertNotNull(waitForResource(device, "issuance-done", 30_000))
        capture("receipt")
        clickByTag(device, "issuance-done")
        assertEquals(1, device.credentialCardTags().size)
    }

    @Test
    fun coldCredentialManagerUsesSavedProvider() {
        WalletComposeE2EHelper.enableLoopbackFixtures()
        openCredentialManagerOffer()
        clickAccept()
        assertNotNull("Credential Manager offer did not finish: ${latestStatus(device)}", waitForResource(device, "wallet.provider.done", 35_000))
        var pickerRequest: Intent? = null
        instrumentation.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<DigitalCredentialCreateActivity>().single()
            pickerRequest = Intent(activity.intent).setClass(context, DigitalCredentialCreateActivity::class.java)
        }
        capture("credential-manager")
        clickByTag(device, "wallet.provider.done")
        WalletComposeE2EHelper.relaunchAndUnlock(context, device)
        val cards = device.credentialCardTags()
        assertEquals(2, cards.size)

        // Destroy the first wallet Activity in the same process. Its handle must not block reset.
        WalletComposeE2EHelper.relaunchAndUnlock(context, device)
        assertEquals(cards, device.credentialCardTags())
        clickByTag(device, "wallet.settingsButton")
        clickByTag(device, "wallet.settingsReset")
        assertTrue(device.wait(Until.hasObject(By.text("Reset wallet?")), 10_000))
        requireNotNull(device.wait(Until.findObject(By.pkg(context.packageName).text("Reset wallet")), 10_000)).click()
        assertTrue(device.wait(Until.hasObject(By.text("Step 1 of 2")), 30_000))

        // A request already handed off by the picker can outlive wallet setup.
        context.startActivity(requireNotNull(pickerRequest).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        assertTrue(device.wait(Until.hasObject(By.text("Open the wallet app and complete Wallet Provider setup before using this wallet.")), 25_000))
        assertFalse(device.hasObject(By.res("wallet.offerAcceptButton")))
        capture("credential-manager-after-reset")
    }

    @Test
    fun optOutKeepsRequiredAndOrdinaryIssuersDistinct() {
        WalletComposeE2EHelper.launch(context)
        WalletComposeE2EHelper.unlock(device)
        WalletComposeE2EHelper.sendDeepLink(context, offer())
        clickAccept()
        assertTrue(device.wait(Until.hasObject(By.textContains("requires Wallet Provider attestation")), 25_000))
        WalletComposeE2EHelper.relaunchAndUnlock(context, device)
        assertEquals(0, device.credentialCardTags().size)
        WalletComposeE2EHelper.sendDeepLink(context, offer("enterprise-mdl"))
        clickAccept()
        assertNotNull(waitForResource(device, "issuance-done", 25_000))
        clickByTag(device, "issuance-done")
        assertEquals(1, device.credentialCardTags().size)
    }

    private fun openCredentialManagerOffer() {
        val offer = runBlocking { resolveEnterpriseOffer(offer()) }
        DigitalCredentialTestIssuer.reset("""{"requests":[{"protocol":"openid4vci-v1","data":$offer}]}""")
        context.startActivity(Intent(context, DigitalCredentialTestIssuerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        device.selectWalletCreateCandidate()
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("capture") != "true") return
        device.waitForIdle(1_000)
        // Compose navigation can still be animating when the accessibility tree becomes idle.
        android.os.SystemClock.sleep(500)
        check(device.takeScreenshot(java.io.File(context.getExternalFilesDir(null), "provider-$name.png")))
    }

    private fun clickAccept() {
        val button = waitForResource(device, "wallet.offerAcceptButton", 25_000)
        assertNotNull("Offer review missing: ${latestStatus(device)}. ${foregroundWindowSnapshot(device)}", button)
        clickByTag(device, "wallet.offerAcceptButton")
    }
}
