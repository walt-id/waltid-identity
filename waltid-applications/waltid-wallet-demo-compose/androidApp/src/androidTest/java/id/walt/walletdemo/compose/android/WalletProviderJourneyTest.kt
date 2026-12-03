package id.walt.walletdemo.compose.android

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.clickByTag
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.credentialCardTags
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.foregroundWindowSnapshot
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.latestStatus
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.setTextByTag
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.waitForResource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI

@RunWith(AndroidJUnit4::class)
class WalletProviderJourneyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    private val phase = InstrumentationRegistry.getArguments().getString("walletProviderJourney")

    // Run each entry point in a fresh instrumentation process. See mobile-e2e-fixtures/README.md.
    @Test
    fun chooseCustomProvider() {
        assumeTrue(phase == "setup")
        WalletComposeE2EHelper.launch(context)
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
        setTextByTag(device, "wallet.provider.origin", "http://127.0.0.1:39206")
        setTextByTag(device, "wallet.provider.service", "demo.wallet.provider")
        setTextByTag(device, "wallet.provider.session", "expired-fixture-session")
        WalletComposeE2EHelper.dismissKeyboard(device)
        clickByTag(device, "wallet.provider.saveCustom")
        requireNotNull(waitForResource(device, "wallet.keySetupEdit.Provider", 10_000))
        requireNotNull(device.wait(Until.findObject(By.text("Demo Wallet Provider")), 10_000))
        check(device.wait(Until.gone(By.res("wallet.provider.saveCustom")), 5_000))
        capture("selected")
        WalletComposeE2EHelper.awaitWalletReady(device)
        offer(39207)
        clickAccept()
        assertTrue(device.wait(Until.hasObject(By.textContains("Refresh the provider session")), 30_000))
        capture("rejected")
        WalletComposeE2EHelper.relaunchAndUnlock(context, device)
        assertEquals(0, device.credentialCardTags().size)
        clickByTag(device, "wallet.settingsButton")
        clickByTag(device, "wallet.settings.provider")
        requireNotNull(waitForResource(device, "wallet.provider.saveSession", 10_000))
        capture("settings")
        setTextByTag(device, "wallet.provider.session", "fixture-session")
        WalletComposeE2EHelper.dismissKeyboard(device)
        clickByTag(device, "wallet.provider.saveSession")
        assertTrue(device.wait(Until.hasObject(By.text("Session settings updated.")), 10_000))
    }

    @Test
    fun coldOfferUsesSavedProvider() {
        assumeTrue(phase == "receive")
        WalletComposeE2EHelper.enableLoopbackFixtures()
        offer(39207)
        WalletComposeE2EHelper.unlock(device, initializeSigningIdentity = false)
        clickAccept()
        assertNotNull(waitForResource(device, "issuance-done", 30_000))
        capture("receipt")
        clickByTag(device, "issuance-done")
        assertEquals(1, device.credentialCardTags().size)
    }

    @OptIn(androidx.credentials.ExperimentalDigitalCredentialApi::class)
    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    @Test
    fun coldCredentialManagerUsesSavedProvider() {
        assumeTrue(phase == "create")
        WalletComposeE2EHelper.enableLoopbackFixtures()
        val offer = URI("http://127.0.0.1:39207/offer-body").toURL().readText()
        val envelope = """{"requests":[{"protocol":"openid4vci-v1","data":$offer}]}"""
        if (InstrumentationRegistry.getArguments().getString("systemPicker") == "true") {
            DigitalCredentialTestIssuer.reset(envelope)
            context.startActivity(Intent(context, DigitalCredentialTestIssuerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            device.selectWalletCreateCandidate()
        } else {
            // Exercise the product Activity with a controlled framework request and the test app's real signer.
            val packageInfo = context.packageManager.getPackageInfo(context.packageName,
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
            val caller = android.service.credentials.CallingAppInfo(context.packageName, requireNotNull(packageInfo.signingInfo))
            val digital = androidx.credentials.CreateDigitalCredentialRequest(requestJson = envelope, origin = null)
            val request = android.service.credentials.CreateCredentialRequest(caller, digital.type, digital.credentialData)
            context.startActivity(Intent(context, DigitalCredentialCreateActivity::class.java)
                .putExtra(android.service.credentials.CredentialProviderService.EXTRA_CREATE_CREDENTIAL_REQUEST, request)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        clickAccept()
        assertNotNull("Credential Manager offer did not finish: ${latestStatus(device)}", waitForResource(device, "wallet.provider.done", 35_000))
        capture("credential-manager")
        clickByTag(device, "wallet.provider.done")
        WalletComposeE2EHelper.relaunchAndUnlock(context, device)
        assertEquals(2, device.credentialCardTags().size)
    }

    @Test
    fun optOutKeepsRequiredAndOrdinaryIssuersDistinct() {
        assumeTrue(phase == "none")
        WalletComposeE2EHelper.launch(context)
        WalletComposeE2EHelper.unlock(device)
        offer(39207)
        clickAccept()
        assertTrue(device.wait(Until.hasObject(By.textContains("requires Wallet Provider attestation")), 25_000))
        WalletComposeE2EHelper.relaunchAndUnlock(context, device)
        assertEquals(0, device.credentialCardTags().size)
        offer(39208)
        clickAccept()
        assertNotNull(waitForResource(device, "issuance-done", 25_000))
        clickByTag(device, "issuance-done")
        assertEquals(1, device.credentialCardTags().size)
    }

    private fun offer(port: Int) = WalletComposeE2EHelper.sendDeepLink(context,
        "openid-credential-offer://?credential_offer_uri=http%3A%2F%2F127.0.0.1%3A$port%2Foffer-body")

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
