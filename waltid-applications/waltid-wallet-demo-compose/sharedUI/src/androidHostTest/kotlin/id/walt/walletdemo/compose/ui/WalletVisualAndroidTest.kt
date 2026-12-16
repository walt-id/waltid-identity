package id.walt.walletdemo.compose.ui

import id.walt.walletdemo.compose.logic.WalletDemoContinuationStatus

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Bounded production content. System bars and provider hosts have separate integration coverage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h852dp-notnight-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class, ExperimentalMaterial3Api::class, ExperimentalRoborazziApi::class)
class WalletVisualAndroidTest {
    private lateinit var previousTimeZone: java.util.TimeZone
    @org.junit.Before fun pinTimeZone() {
        previousTimeZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
    }
    @org.junit.After fun restoreTimeZone() { java.util.TimeZone.setDefault(previousTimeZone) }

    @Test fun credentialStatusHome() = scenario { credentialStatusHome() }
    @Test fun credentialStatusMixedArtwork() = scenario { credentialStatusMixedArtwork() }
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-night-mdpi")
    fun credentialStatusMixedArtworkRtl() = scenario(fontScale = 1.5f) { credentialStatusMixedArtwork(rtl = true) }
    @Test fun credentialStatusDetailsClear() = scenario { credentialStatusDetails() }
    @Test fun credentialStatusDetailsAdverse() = scenario { credentialStatusDetails(adverse = true) }
    @Test fun credentialStatusDetailsExpanded() = scenario { credentialStatusDetails(adverse = true, expanded = true) }
    @Test fun credentialStatusKinds() = scenario { credentialStatusKinds() }
    @Test fun credentialStatusSharing() = scenario(sheetHost = true) { credentialStatusSharing() }
    @Test fun credentialStatusConfirmation() = scenario(sheetHost = true) { credentialStatusConfirmation() }
    @Test fun credentialStatusPaymentConfirmation() = scenario(sheetHost = true) { credentialStatusConfirmation(payment = true) }
    @Test fun credentialStatusPayment() = scenario(sheetHost = true) { credentialStatusPayment() }
    @Test fun credentialStatusSettingsPartial() = scenario { credentialStatusSettings() }
    @Test fun credentialStatusSettingsChecking() = scenario { credentialStatusSettings(checking = true) }
    @Test fun credentialStatusSettingsHelp() = scenario { credentialStatusSettings(helpExpanded = true) }
    @Test fun credentialStatusBackgroundOff() = scenario { credentialStatusBackgroundSettings() }
    @Test fun credentialStatusBackgroundPaused() = scenario { credentialStatusBackgroundSettings(paused = true) }
    @Test fun credentialStatusHomeNotice() = scenario { credentialStatusHomeNotice() }
    @Test
    @Config(qualifiers = "en-rUS-w393dp-h852dp-night-mdpi")
    fun credentialStatusHomeNoticeDark() = scenario { credentialStatusHomeNotice(dark = true) }
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-night-mdpi")
    fun credentialStatusCompactRtl() = scenario(fontScale = 1.5f) { credentialStatusKinds(compactRtl = true) }

    @Test fun walletOpening() = scenario { walletOpening() }
    @Test fun walletOpeningFailure() = scenario { walletOpening(failure = true) }
    @Test fun walletProviderSetup() = scenario { walletProviderSetup() }
    @Test fun walletProviderSettings() = scenario { settingsRoot("provider") }
    @Test fun pinStorageUnavailable() = scenario { pinStorageUnavailable() }
    @Test fun resetConfirmation() = scenario(sheetHost = true) { settingsRoot("reset_confirmation") }

    @Test fun controls() = scenario { controls() }
    @Test fun controlsRtl() = scenario { controls(rtl = true) }
    @Test fun dateValues() = scenario { dateValues() }
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-notnight-mdpi")
    fun dateValuesCompactRtl() = scenario(fontScale = 1.5f) { dateValues(rtl = true) }

    @Test fun settingsReader() = scenario { settingsRoot("reader") }
    @Test fun settingsReaderRequired() = scenario { settingsRoot("reader_required") }
    @Test fun readerTrustImport() = scenario(sheetHost = true) { readerTrustImport() }
    @Test fun settingsDcApiEnabled() = scenario { settingsRoot("dc_api") }
    @Test fun settingsDcApiDisabled() = scenario { settingsRoot("dc_api", reviewEnabled = false) }
    @Test fun historyList() = scenario { historyList(more = false) }
    @Test fun historyActivity() = scenario { historyList(more = true) }
    @Test fun historySharing() = scenario { historyReview(issuance = false) }
    @Test fun historyIssuance() = scenario { historyReview(issuance = true) }
    @Test fun settingsMigration() = scenario { settingsRoot("migration") }
    @Test fun settingsNearby() = scenario { settingsRoot("nearby") }
    @Test fun settingsConnection() = scenario { settingsRoot("connection") }
    @Test fun settingsTechnical() = scenario { settingsRoot("technical") }
    @Test fun accountEmpty() = scenario { account("empty") }
    @Test fun accountBusy() = scenario { account("busy") }
    @Test fun accountExpired() = scenario { account("expired") }
    @Test fun nearbyPermission() = scenario { nearbyState("permission") }
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-notnight-mdpi")
    fun nearbyReview() = scenario(fontScale = 1.5f) { nearbyState("review") }
    @Test fun readerMixed() = scenario { nearbyState("reader.mixed") }
    @Test fun readerUntrusted() = scenario { nearbyState("reader.untrusted") }
    @Test fun readerUnsigned() = scenario { nearbyState("reader.unsigned") }
    @Test fun deliveryPrevious() = scenario { nearbyState("delivery.previous") }
    @Test fun deliveryUncertain() = scenario { nearbyState("delivery.uncertain") }
    @Test fun deliveryBoth() = scenario { nearbyState("delivery.both") }
    @Test fun consentDisclosure() = scenario(sheetHost = true) { consentDisclosure() }
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-night-mdpi")
    fun compactVerifierWarning() = scenario(fontScale = 1.5f, sheetHost = true) { consentDisclosure(compact = true) }
    @Test fun nearbyExpired() = scenario { nearbyState("expired") }
    @Test fun nearbyReceipt() = scenario { nearbyState("receipt") }
    @Test fun externalReceiving() = scenario(sheetHost = true) { externalReceiving() }
    @Test fun externalUnavailableCallback() = scenario(sheetHost = true) { externalReceiving(unavailable = true) }
    @Test fun remoteSharingReview() = scenario(sheetHost = true) { remoteSharingReview() }
    @Test fun providerSharingReview() = scenario(sheetHost = true) { providerSharingReview() }
    @Test fun sharingInformationSelected() = scenario(sheetHost = true) { sharingInformation() }
    @Test fun sharingInformationDates() = scenario(sheetHost = true) { sharingInformation(dates = true) }
    @Test fun sharingInformationAlternative() = scenario(sheetHost = true) { sharingInformation(alternative = true) }
    @Test fun sharingInformationMultiple() = scenario(sheetHost = true) { sharingInformation(multiple = true) }
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-night-mdpi")
    fun compactProviderSharingReview() = scenario(fontScale = 1.5f, sheetHost = true) { providerSharingReview(compact = true) }
    @Test fun providerOfferReview() = scenario(sheetHost = true) { providerOfferReview() }
    @Test fun scheduledPaymentTerms() = scenario(sheetHost = true) { paymentTerms(recurring = false) }
    @Test fun scheduledPaymentTermsDetails() = scenario(sheetHost = true) { paymentTerms(recurring = false, details = true) }
    @Test fun recurringPaymentTerms() = scenario(sheetHost = true) { paymentTerms(recurring = true) }
    @Test fun recurringPaymentTermsDetails() = scenario(sheetHost = true) { paymentTerms(recurring = true, details = true) }
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-notnight-mdpi", fontScale = 1.5f)
    fun recurringPaymentTermsLargeText() = scenario(fontScale = 1.5f, sheetHost = true) { paymentTerms(recurring = true, compact = true) }
    @Test fun paymentLoading() = scenario { paymentState(blocked = false) }
    @Test fun paymentBlocked() = scenario { paymentState(blocked = true) }
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-notnight-mdpi")
    fun paymentLocalizedCompact() = scenario(fontScale = 1.5f) { localizedPayment() }


    @Test fun providerReceivingPreparing() = scenario(sheetHost = true) { providerReceivingState("preparing") }
    @Test fun providerReceivingAuthorization() = scenario(sheetHost = true) { providerReceivingState("authorization") }
    @Test fun providerReceivingFailure() = scenario(sheetHost = true) { providerReceivingState("failure") }
    @Test fun providerReceivingPartialResult() = scenario(sheetHost = true) { providerReceivingState("partial_result") }
    @Test fun providerPreparing() = scenario(sheetHost = true) { providerSharingStatus() }
    @Test fun providerFailure() = scenario(sheetHost = true) { providerSharingStatus(failure = true) }

    @Test fun keyApprovalUnavailable() = scenario { keySetup("approval_unavailable") }
    @Test fun keySummary() = scenario { keySetup("summary") }
    @Test fun keyRecovery() = scenario { keySetup("recovery") }
    @Test fun keyStorage() = scenario { keySetup("storage") }
    @Test fun keyApproval() = scenario { keySetup("approval") }

    @Test fun accessRejected() = scenario { walletAccess("rejected") }
    @Test fun accessBiometricFallback() = scenario { walletAccess("biometric_fallback") }
    @Test fun accessBiometricUnavailable() = scenario { walletAccess("biometric_unavailable") }
    @Test fun accessBiometricLockout() = scenario { walletAccess("biometric_lockout") }
    @Test fun accessSettings() = scenario { walletAccess("default") }
    @Test fun accessCurrentPin() = scenario { walletAccess("current_pin") }
    @Test fun accessNewPin() = scenario { walletAccess("new_pin") }
    @Test fun accessConfirmation() = scenario { walletAccess("confirmation") }
    @Test fun accessSaveFailure() = scenario { walletAccess("save_failure") }
    @Test fun accessPinChanged() = scenario { walletAccess("pin_changed") }

    @Test fun pinSetup() = scenario { pin("setup") }
    @Test fun pinMismatch() = scenario { pin("mismatch") }
    @Test fun pinConfirmation() = scenario { pin("confirmation") }
    @Test fun pinBiometricPrompt() = scenario { pin("biometric_prompt") }
    @Test fun pinUnlock() = scenario { pin("unlock") }
    @Test fun pinRtl() = scenario { pin("rtl") }
    @Test fun biometricCancelled() = scenario { biometricSetup() }
    @Test fun biometricUnavailable() = scenario { biometricSetup(unavailable = true) }
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-night-mdpi")
    fun pinCompact() = scenario(fontScale = 1.5f) { pin("compact_dark_large_text") }

    @Test fun homeEmpty() = scenario { walletHome(empty = true) }
    @Test fun homeCredential() = scenario { walletHome() }
    @Test fun scanEmpty() = scenario { scanner("empty") }
    @Test fun scanFido() = scenario { scanner("fido", fidoHandoffSupported = true) }
    @Test fun scanWebLink() = scenario { scanner("link") }

    @Test
    fun settingsRoot() = scenario { settingsRoot() }

    @Test
    fun credentialDetails() = scenario { credentialDetails() }

    @Test
    fun localizedCredentialDetails() = scenario { localizedCredentialDetails() }

    @Test
    fun batchOffer() = scenario { batchOffer() }

    @Test fun singleOffer() = scenario { singleOffer() }

    @Test
    fun offerDefinitions() = scenario { offerDefinitions() }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-night-mdpi")
    fun compactBatchOffer() = scenario(fontScale = 1.5f) { batchOffer(compact = true) }

    @Test
    fun batchOfferWithNothingSelected() = scenario { batchOffer(noneSelected = true) }

    @Test
    fun paymentReview() = scenario(sheetHost = true) { paymentReview() }

    @Test
    fun credentialImages() = scenario { credentialImages() }

    @Test
    fun partialBatchResult() = scenario { partialBatchResult() }

    @Test fun localSaveResult() = scenario { partialBatchResult(WalletDemoContinuationStatus.AwaitingLocalSave) }
    @Test fun remoteUncertainResult() = scenario { partialBatchResult(WalletDemoContinuationStatus.RemoteOutcomeUncertain) }
    @Test fun storageUncertainResult() = scenario { partialBatchResult(WalletDemoContinuationStatus.StorageOutcomeUncertain) }
    @Test fun partialFailureResult() = scenario { partialBatchResult(failure = true) }
    @Test fun missingSavedDetails() = scenario { partialBatchResult(missingDetails = true) }


    @Test
    fun nearbyReady() = scenario { nearbyReady() }

    private fun scenario(fontScale: Float = 1f, sheetHost: Boolean = false, block: WalletVisualScenarios.() -> Unit) = runAndroidComposeUiTest<ComponentActivity> {
        // Dialog captures include the test Activity behind them. Demo hosts have no action bar.
        if (sheetHost) runOnUiThread { requireNotNull(activity).actionBar?.hide() }
        WalletVisualScenarios(this, captureImage = { id, direction ->
            val directory = checkNotNull(System.getProperty("roborazzi.output.dir")) { "Roborazzi output directory is not configured" }
            val root = if (id == "settings.reset.confirmation")
                onNode(isRoot() and hasAnyDescendant(hasTestTag(WalletUiTestTags.SettingsResetConfirm)))
            else if (id.endsWith(".unsigned_confirmation"))
                onNode(isRoot() and hasAnyDescendant(hasTestTag("payment-unsigned-confirm")))
            else if (id.startsWith("external.") || id.startsWith("sharing.") || id.startsWith("receiving.provider") || id == "settings.reader.import_review" || id.startsWith("payment."))
                onNode(isRoot() and hasAnyDescendant(hasTestTag("wallet.review.sheet"))) else onRoot()
            val configuration = requireNotNull(activity).resources.configuration
            val density = requireNotNull(activity).resources.displayMetrics.density
            val metadata: Map<String, Any> = mapOf(
                "runId" to (System.getenv("WALLET_VISUAL_RUN_ID") ?: ""),
                "sha" to (System.getenv("WALLET_VISUAL_SHA") ?: ""),
                "fingerprint" to (System.getenv("WALLET_VISUAL_FINGERPRINT") ?: ""),
                "id" to id, "renderer" to "android", "kind" to "deterministic",
                "viewportWidth" to configuration.screenWidthDp, "viewportHeight" to configuration.screenHeightDp,
                "scale" to density.toDouble(), "fontScale" to fontScale.toDouble(),
                "theme" to if (configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES) "dark" else "light",
                "locale" to configuration.locales[0].toLanguageTag(), "timezone" to java.util.TimeZone.getDefault().id,
                "layoutDirection" to direction)
            root.captureRoboImage("$directory/android-api35-phone-en-light/$id.png",
                roborazziOptions = com.github.takahirom.roborazzi.RoborazziOptions(contextData = metadata))
        }, platformTheme = { content ->
            // Android RenderThread ripples do not follow the Compose test clock.
            // These are settled-state screenshots; interaction feedback remains enabled in the app.
            CompositionLocalProvider(LocalRippleConfiguration provides null,
                LocalDensity provides Density(LocalDensity.current.density, fontScale), content = content)
        }).execute(block)
    }
}
