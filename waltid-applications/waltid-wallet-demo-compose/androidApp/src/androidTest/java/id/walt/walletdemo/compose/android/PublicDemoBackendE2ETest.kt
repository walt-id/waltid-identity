package id.walt.walletdemo.compose.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.activeWindow
import androidx.test.uiautomator.waitForStable
import id.walt.mobile.test.backend.DemoPayment
import id.walt.mobile.test.backend.DemoTestBackend
import id.walt.mobile.test.backend.EudiTestBackend
import id.walt.wallet2.mobile.Wallet
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.CREDENTIAL_OPERATION_TIMEOUT
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.UI_ELEMENT_TIMEOUT
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.VERIFIER_POLLING_TIMEOUT
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.assertClaimValueVisibleAfterScrolling
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.assertTextVisibleAfterScrolling
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.clickByTag
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.dismissKeyboard
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.launchAndUnlock
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.relaunchAndUnlock
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.latestStatus
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.sendDeepLink
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.setTextByTag
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.waitForResource
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.waitForResourceAfterScrolling
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.waitForStatus
import id.walt.walletdemo.compose.logic.openAndroidDemoWallet
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class PublicDemoBackendE2ETest {

    @Test
    fun scheduledPaymentReviewAgainstPublicDemo() = reviewAndCancelPayment(DemoPayment.SCHEDULED)

    @Test
    fun recurringPaymentReviewAgainstPublicDemo() = reviewAndCancelPayment(DemoPayment.RECURRING)

    private fun reviewAndCancelPayment(payment: DemoPayment) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val offer = DemoTestBackend.createOffer(DemoTestBackend.scaPaymentSdJwtScenario)
        WalletGalleryEvidence.request("issuance", offer.offerUrl)
        launchAndUnlock(context, device)
        sendDeepLink(context, offer.offerUrl)
        assertReview(device, "wallet.offerAcceptButton")
        clickByTag(device, "wallet.offerAcceptButton")
        assertReview(device, "issuance-done")
        clickByTag(device, "issuance-done")
        assertHome(device)
        val session = DemoTestBackend.createScaPaymentVerifierSession(payment)
        WalletGalleryEvidence.request("presentation", session.authorizationRequestUri)
        sendDeepLink(context, session.authorizationRequestUri)
        assertReview(device, "wallet.presentationSubmitButton")
        WalletPaymentReviewE2E.review(device, payment, "wallet-payment-${payment.name.lowercase()}")
        clickByTag(device, "wallet.presentationRejectButton")
        val info = DemoTestBackend.waitForVerifierFailure(session.sessionId, "access_denied", VERIFIER_POLLING_TIMEOUT)
        val raw = info["presented_raw_data"]
        assertTrue("Cancellation must not release a proof", raw == null || raw == JsonNull ||
            raw.jsonObject["vpToken"].let { it == null || it == JsonNull })
    }

    @Test
    fun automaticallyAttestsEudiIssuanceBeforeAndAfterRelaunch() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        launchAndUnlock(context, device)
        val wallet = openAndroidDemoWallet(context, demoWalletConfig()).wallet
        try {
            verifyEudiIssuanceBeforeAndAfterRelaunch(context, device, wallet)
        } finally {
            wallet.close()
        }
    }

    private suspend fun verifyEudiIssuanceBeforeAndAfterRelaunch(context: Context, device: UiDevice, wallet: Wallet) {
        var previousIds = wallet.credentialSummaries().map { it.id }.toSet()
        repeat(2) { index ->
            if (index == 1) {
                relaunchAndUnlock(context, device)
                assertEquals("Relaunch must retain every stored credential", previousIds,
                    wallet.credentialSummaries().map { it.id }.toSet())
            }
            val offer = EudiTestBackend.generateOffer()
            sendDeepLink(context, offer.offerUrl)
            assertReview(device, "wallet.offerAcceptButton")
            setTextByTag(device, "wallet.txCodeInput", offer.txCode)
            dismissKeyboard(device)
            clickByTag(device, "wallet.offerAcceptButton")
            assertReview(device, "issuance-done")
            assertTextVisibleAfterScrolling(device, listOf("Saved · 1"), "EUDI credential was not saved")
            clickByTag(device, "issuance-done")
            assertHome(device)
            val storedIds = wallet.credentialSummaries().map { it.id }.toSet()
            assertTrue("Issuance must retain existing credentials", storedIds.containsAll(previousIds))
            val added = storedIds - previousIds
            previousIds = storedIds
            assertEquals("EUDI issuance must add exactly one stored credential", 1, added.size)
            val credentialId = added.single()
            val card = "wallet.credentialCard.$credentialId"
            assertNotNull(waitForResourceAfterScrolling(device, card, UI_ELEMENT_TIMEOUT))
            clickByTag(device, card)
            assertEudiStatusRefresh(device, credentialId)
            device.pressBack()
            assertHome(device)
        }
    }

    private fun assertEudiStatusRefresh(device: UiDevice, credentialId: String) {
        val refresh = "credential-status-check-$credentialId"
        assertNotNull("EUDI PID must expose a supported status check",
            waitForResourceAfterScrolling(device, refresh, UI_ELEMENT_TIMEOUT))
        assertTrue(device.wait(Until.hasObject(By.res(refresh).enabled(true)), UI_ELEMENT_TIMEOUT))
        clickByTag(device, refresh)
        assertTrue("EUDI PID must have an authenticated fresh result",
            device.wait(Until.hasObject(By.text("Status clear")), UI_ELEMENT_TIMEOUT))
        val checked = "credential-status-last-checked-$credentialId"
        assertTrue(device.wait(Until.hasObject(By.res(refresh).enabled(true)), UI_ELEMENT_TIMEOUT))
        val before = requireNotNull(waitForResourceAfterScrolling(device, checked, UI_ELEMENT_TIMEOUT)).text
        assertNotNull(before)
        clickByTag(device, refresh)
        assertTrue("Manual refresh must advance the successful check time",
            device.wait(Until.hasObject(By.res(checked).text(Pattern.compile("(?s)(?!${Pattern.quote(before)}$).+"))), UI_ELEMENT_TIMEOUT))
        assertTrue(device.hasObject(By.text("Status clear")))
        assertFalse(device.hasObject(By.text("Status outdated")))
    }

    @Test
    fun transactionCodePromptRejectsWrongCodeAndRetriesAgainstPublicDemoIssuer2() = runBlocking {
        val scenario = DemoTestBackend.presentationScenarios.first { it.id == "eudi-pid-mdoc" }
        val offer = DemoTestBackend.createOffer(scenario, withGeneratedTransactionCode = true)
        val transactionCode = requireNotNull(offer.txCode) {
            "Public demo issuer2 did not return a transaction code"
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)

        launchAndUnlock(context, device)
        sendDeepLink(context, offer.offerUrl)
        assertReview(device, "wallet.offerAcceptButton")

        setTextByTag(device, "wallet.txCodeInput", incorrectCodeFor(transactionCode))
        dismissKeyboard(device)
        clickByTag(device, "wallet.offerAcceptButton")
        assertNotNull("The rejection must remain visible in the reviewed offer",
            waitForResourceAfterScrolling(device, "wallet.status", CREDENTIAL_OPERATION_TIMEOUT))
        assertTrue(
            "Incorrect transaction code was not rejected. Latest status: ${latestStatus(device)}",
            waitForStatus(
                device = device,
                timeoutMs = CREDENTIAL_OPERATION_TIMEOUT,
                matcher = { it.startsWith("Receive failed") },
                failurePrefixes = emptyList(),
            ),
        )

        // The reviewed offer remains active so the corrected code can be retried directly.
        setTextByTag(device, "wallet.txCodeInput", transactionCode)
        dismissKeyboard(device)
        clickByTag(device, "wallet.offerAcceptButton")
        assertReview(device, "issuance-done")
    }

    @Test
    fun receiveAndPresentAgainstPublicDemoIssuer2Verifier2() = runBlocking {
        val scenario = DemoTestBackend.presentationScenarios.first { it.id == "eudi-pid-mdoc" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)

        awaitDemoNetwork(context)
        val offer = DemoTestBackend.createOffer(scenario)
        WalletGalleryEvidence.request("issuance", offer.offerUrl)
        launchAndUnlock(context, device)

        sendDeepLink(context, offer.offerUrl)
        assertReview(device, "wallet.offerAcceptButton")
        WalletGalleryEvidence.capture(device, "wallet-issuance-eudi-pid-mdoc-review")
        val offeredInformation = requireNotNull(device.findObject(By.res(Pattern.compile("issuance-details-.*"))))
        clickByTag(device, offeredInformation.resourceName)
        assertReview(device, "issuance-credential-details")
        assertEquals("One information header must own the offer details", 1,
            device.findObjects(By.text("Credential information")).size)
        assertFalse("Offer actions must not remain under details", device.hasObject(By.res("wallet.offerAcceptButton")))
        captureHost(device, "offer-information")
        clickByTag(device, "wallet-detail-back")
        assertReview(device, "wallet.offerAcceptButton")
        clickByTag(device, "wallet.offerAcceptButton")
        assertReview(device, "issuance-done")
        assertTrue("No credentials were shown in UI", device.findObject(By.text("No credentials")) == null)

        clickByTag(device, "issuance-done")
        assertHome(device)
        awaitDemoNetwork(context)
        val session = DemoTestBackend.createVerifierSession(scenario)
        WalletGalleryEvidence.request("presentation", session.authorizationRequestUri)
        sendDeepLink(context, session.authorizationRequestUri)
        assertReview(device, "wallet.presentationSubmitButton")
        WalletGalleryEvidence.capture(device, "initial-review")
        assertTextVisibleAfterScrolling(device, listOf("Information to share"), "Shared information section missing")
        captureHost(device, "requested-information")
        assertTextVisibleAfterScrolling(device, listOf("Given name", "Family name"), "Requested fields missing from consent")
        assertReview(device, "wallet.presentationSubmitButton")
        WalletGalleryEvidence.capture(device, "wallet-presentation-eudi-pid-mdoc-review")

        clickByTag(device, "wallet.presentationSubmitButton")
        val presentSuccess = waitForStatus(
            device = device,
            timeoutMs = CREDENTIAL_OPERATION_TIMEOUT,
            matcher = { it.startsWith("Presentation sent") || it.startsWith("Presentation finished") },
            failurePrefixes = listOf("Present failed", "Receive failed", "Bootstrap failed")
        )
        assertTrue("Presentation did not complete in app. Latest status: ${latestStatus(device)}", presentSuccess)

        val statusAfterPresent = latestStatus(device)
        assertTrue(
            "Presentation failed in app. Latest status: $statusAfterPresent",
            !statusAfterPresent.startsWith("Present failed") &&
                !statusAfterPresent.startsWith("Receive failed") &&
                !statusAfterPresent.startsWith("Bootstrap failed")
        )
        assertTrue(
            "Wallet app is no longer in foreground after presentation flow",
            device.currentPackageName == context.packageName
        )

        DemoTestBackend.waitForVerifierSuccess(session.sessionId, timeoutMs = VERIFIER_POLLING_TIMEOUT)
        assertReview(device, "wallet.presentationDone")
        assertFalse(device.hasObject(By.res("wallet.presentationInput")))
        captureHost(device, "sharing-result")
        clickByTag(device, "wallet.presentationDone")
        assertHome(device)
    }

    @Test
    fun transactionDataPreviewAgainstPublicDemoIssuer2Verifier2() = runBlocking {
        val scenario = DemoTestBackend.transactionDataPresentationScenario
        val offer = DemoTestBackend.createOffer(scenario)

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)

        launchAndUnlock(context, device)

        sendDeepLink(context, offer.offerUrl)
        assertReview(device, "wallet.offerAcceptButton")
        clickByTag(device, "wallet.offerAcceptButton")
        assertReview(device, "issuance-done")

        clickByTag(device, "issuance-done")
        val session = DemoTestBackend.createTransactionDataVerifierSession(scenario)
        sendDeepLink(context, session.authorizationRequestUri)
        assertReview(device, "wallet.presentationSubmitButton")

        val stableWindow = device.activeWindow().waitForStable(stableTimeoutMs = UI_ELEMENT_TIMEOUT)
        assertTrue("Transaction-data review did not stabilize before capture", !stableWindow.isTimeout)
        stableWindow.screenshot?.recycle()
        val screenshot = File("/sdcard/Download/wal1077-compose-android-transaction-data.png")
        if (device.takeScreenshot(screenshot)) {
            println("WAL1077_SCREENSHOT=${screenshot.absolutePath}")
        } else {
            println("WAL1077_SCREENSHOT_CAPTURE_FAILED=${screenshot.absolutePath}")
        }

        assertTextVisibleAfterScrolling(
            device,
            listOf("Review payment"),
            "Payment review title missing",
        )
        assertClaimValueVisibleAfterScrolling(
            device = device,
            path = "transactionData[0].details.amount",
            label = "Amount",
            expectedValues = listOf("42.00", "EUR"),
            message = "Payment amount or currency missing",
        )
        assertClaimValueVisibleAfterScrolling(
            device = device,
            path = "transactionData[0].details.merchant_name",
            label = "Merchant name",
            expectedValues = listOf("ACME Corp"),
            message = "Payment merchant name missing",
        )
    }

    // A cold emulator can finish booting before it has a default route. Wait before
    // the two session-creating POSTs so a failed request is never replayed.
    private suspend fun awaitDemoNetwork(context: Context) {
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val deadline = SystemClock.elapsedRealtime() + UI_ELEMENT_TIMEOUT
        while (connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) {
            check(SystemClock.elapsedRealtime() < deadline) { "No validated network for the public demo" }
            delay(250)
        }
    }

    private fun assertReview(device: UiDevice, tag: String) {
        assertNotNull("Wallet surface $tag did not appear. Latest status: ${latestStatus(device)}",
            waitForResource(device, tag, CREDENTIAL_OPERATION_TIMEOUT))
    }

    private fun assertHome(device: UiDevice) {
        assertReview(device, "wallet.scanButton")
        assertFalse("Completion must return Home, not the legacy request form",
            device.hasObject(By.res("wallet.presentationInput")))
        assertFalse(device.hasObject(By.res("wallet.presentationSubmitButton")))
    }

    private fun captureHost(device: UiDevice, name: String) {
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        val directory = File(output, "wallet-refinement-host").apply { mkdirs() }
        assertTrue("Could not capture $name", device.takeScreenshot(File(directory, "$name.png")))
    }

    private fun incorrectCodeFor(code: String): String {
        require(code.isNotEmpty()) { "Transaction code must not be empty" }
        val replacement = if (code.last() == '0') '1' else '0'
        return code.dropLast(1) + replacement
    }
}
