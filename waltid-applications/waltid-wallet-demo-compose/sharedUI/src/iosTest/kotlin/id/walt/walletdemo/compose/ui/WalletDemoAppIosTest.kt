package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.LocalSystemTheme
import androidx.compose.ui.SystemTheme
import androidx.compose.ui.test.ExperimentalTestApi
import kotlin.test.Test

@OptIn(InternalComposeUiApi::class)
class WalletDemoAppIosTest {
    @Test fun duplicateResolvedLinkPreservesSelectionsInTheSameSheet() = scenarios.duplicateResolvedLinkPreservesSelectionsInTheSameSheet()

    @Test fun externalOfferFailureRemainsVisibleAndCanBeCorrected() = scenarios.externalOfferFailureRemainsVisibleAndCanBeCorrected()

    @Test fun keySetupDefaultNeedsOneConfirmation() = scenarios.keySetupDefaultNeedsOneConfirmation()

    @Test fun revokedWalletUnitShowsProviderRecoveryAndDone() = scenarios.revokedWalletUnitShowsProviderRecoveryAndDone()

    @Test fun pendingIssuanceIsReachableAndSavedDetailsDoNotResumeIt() = scenarios.pendingIssuanceIsReachableAndSavedDetailsDoNotResumeIt()

    @Test fun walletAccessChangesPinUsingTheSharedEntryFlow() = scenarios.walletAccessChangesPinUsingTheSharedEntryFlow()

    @Test fun biometricUnlockTakesPrecedenceThenFocusesPinAfterDecline() = scenarios.biometricUnlockTakesPrecedenceThenFocusesPinAfterDecline()

    @Test fun pinSetupRequiresFourDigitsAndMatchingConfirmation() = scenarios.pinSetupRequiresFourDigitsAndMatchingConfirmation()
    @Test fun pinConfirmationPromptsBiometricsAndDeclineCompletesSetup() = scenarios.pinConfirmationPromptsBiometricsAndDeclineCompletesSetup()

    @Test fun scannerPastePreservesEditsAndNeverStartsAFlow() = scenarios.scannerPastePreservesEditsAndNeverStartsAFlow()

    @Test fun scannerResolvesWebLinksAndKeepsFailureRecoverable() = scenarios.scannerResolvesWebLinksAndKeepsFailureRecoverable()

    @Test fun scannerBackCancelsLinkResolution() = scenarios.scannerBackCancelsLinkResolution()

    @Test
    fun singleOfferCopyControlsRespectTheAdvertisedLimit() =
        scenarios.singleOfferCopyControlsRespectTheAdvertisedLimit()

    private val scenarios = WalletDemoAppTestScenarios { content ->
        // Headless Skiko tests have no UIKit window; reading its fallback display theme can block.
        // Compose 1.12 has no replacement for this override yet:
        // https://kotlinlang.org/docs/multiplatform/whats-new-compose-112.html#breaking-changes-and-deprecations
        CompositionLocalProvider(LocalSystemTheme provides SystemTheme.Light, content = content)
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun proximityQrFitsWalletChromeWithoutScrolling() = scenarios.proximityQrFitsWalletChromeWithoutScrolling()

    @Test
    fun keySetupGroupsChoicesAndConfirmsSelectedConfiguration() = scenarios.keySetupGroupsChoicesAndConfirmsSelectedConfiguration()

    @Test
    fun pinStorageFailureStaysLockedUntilRetrySucceeds() =
        scenarios.pinStorageFailureStaysLockedUntilRetrySucceeds()

    @Test
    fun pinSetupOffersPINOnlyWhenBiometricsAreUnavailable() =
        scenarios.pinSetupOffersPINOnlyWhenBiometricsAreUnavailable()

    @Test
    fun pinScreenRefreshesBiometricAvailabilityWhenItBecomesAvailable() =
        scenarios.pinScreenRefreshesBiometricAvailabilityWhenItBecomesAvailable()

    @Test
    fun pinSetupKeepsClearReachable() =
        scenarios.pinSetupKeepsClearReachable()

    @Test
    fun pinSetupDoesNotAskForSigningApproval() =
        scenarios.pinSetupDoesNotAskForSigningApproval()

    @Test
    fun credentialsTabShowsCompactCardsAndNavigatesToDetails() =
        scenarios.credentialsTabShowsCompactCardsAndNavigatesToDetails()

    @Test
    fun credentialsTabWaitsForCredentialRead() = scenarios.credentialsTabWaitsForCredentialRead()

    @Test
    fun credentialsTabDoesNotShowEmptyOnLoadFailure() = scenarios.credentialsTabDoesNotShowEmptyOnLoadFailure()

    @Test
    fun credentialsTabShowsEmptyStateAndUpdatesAfterReceive() =
        scenarios.credentialsTabShowsEmptyStateAndUpdatesAfterReceive()

    @Test
    fun receiveTabCanStartNewFlowAfterSuccess() =
        scenarios.receiveTabCanStartNewFlowAfterSuccess()

    @Test
    fun receiveDetailsStayScopedToReceiveTabNavigationStack() =
        scenarios.receiveDetailsStayScopedToReceiveTabNavigationStack()

    @Test
    fun receiveReviewPreventsDuplicateAcceptanceWhileReceiving() =
        scenarios.receiveReviewPreventsDuplicateAcceptanceWhileReceiving()

    @Test
    fun transactionCodeOfferCanBeDeclinedWithoutCode() =
        scenarios.transactionCodeOfferCanBeDeclinedWithoutCode()

    @Test
    fun authorizationCodeOfferExplainsIssuerSignIn() =
        scenarios.authorizationCodeOfferExplainsIssuerSignIn()

    @Test
    fun offerClaimsUseSemanticGroupsAndInclusionLabels() =
        scenarios.offerClaimsUseSemanticGroupsAndInclusionLabels()

    @Test
    fun scannerRoutesOfferWithoutAcceptingAndBackDiscardsReview() = scenarios.scannerRoutesOfferWithoutAcceptingAndBackDiscardsReview()

    @Test
    fun scannerBlocksUnsupportedCodesAndRecognizesInlineWebRequests() = scenarios.scannerBlocksUnsupportedCodesAndRecognizesInlineWebRequests()

    @Test
    fun walletHomeExposesUnifiedScanAndNearby() =
        scenarios.walletHomeExposesUnifiedScanAndNearby()

    @Test
    fun embeddedPresentationJourneyKeepsWalletChrome() =
        scenarios.embeddedPresentationJourneyKeepsWalletChrome()

    @Test
    fun presentTabAllowsPreviewAndDeclineWithoutCredentials() =
        scenarios.presentTabAllowsPreviewAndDeclineWithoutCredentials()

    @Test
    fun invalidPresentationCanBeDismissedLocallyOrReportedToVerifier() =
        scenarios.invalidPresentationCanBeDismissedLocallyOrReportedToVerifier()

    @Test
    fun presentTabPreviewsCredentialsAndCanStartNewFlowAfterSuccess() =
        scenarios.presentTabPreviewsCredentialsAndCanStartNewFlowAfterSuccess()

    @Test
    fun presentTabDeclineSendsProtocolRejection() =
        scenarios.presentTabDeclineSendsProtocolRejection()

    @Test
    fun presentTabShowsUnencryptedResponseState() =
        scenarios.presentTabShowsUnencryptedResponseState()

    @Test
    fun presentationDisclosureImagesRenderAsImages() =
        scenarios.presentationDisclosureImagesRenderAsImages()

    @Test
    fun presentationWithoutVerifierDisplayKeepsClientIdInTechnicalDetails() =
        scenarios.presentationWithoutVerifierDisplayKeepsClientIdInTechnicalDetails()

    @Test
    fun presentationInformationUnionsDuplicateCredentialOptions() =
        scenarios.presentationInformationUnionsDuplicateCredentialOptions()

    @Test
    fun presentationReviewSurvivesReturningFromTheWallet() =
        scenarios.presentationReviewSurvivesReturningFromTheWallet()

    @Test
    fun presentationRequestKeepsProgressVisibleUntilReviewIsReady() =
        scenarios.presentationRequestKeepsProgressVisibleUntilReviewIsReady()

    @Test
    fun deepLinksRouteToReceiveAndPresentTabs() =
        scenarios.deepLinksRouteToReceiveAndPresentTabs()

    @Test
    fun duplicateExternalLinksPreserveReviewUntilExplicitlyClosed() =
        scenarios.duplicateExternalLinksPreserveReviewUntilExplicitlyClosed()

    @Test
    fun credentialsPersistAcrossControllerRecreation() =
        scenarios.credentialsPersistAcrossControllerRecreation()

    @Test
    fun customBrandingTitleAppearsInTheHeader() =
        scenarios.customBrandingTitleAppearsInTheHeader()

    @Test
    fun sharingApprovalPreferenceIsConsistentAndPersistsAcrossJourneys() =
        scenarios.sharingApprovalPreferenceIsConsistentAndPersistsAcrossJourneys()

    @Test
    fun settingsReplacesHeaderLockAndShowsDidAndKey() =
        scenarios.settingsReplacesHeaderLockAndShowsDidAndKey()

    @Test
    fun technicalCopyPreservesFullValueWithoutChangingExpansion() =
        scenarios.technicalCopyPreservesFullValueWithoutChangingExpansion()

    @Test
    fun copyIsCancelledWhenRowLeavesComposition() = scenarios.copyIsCancelledWhenRowLeavesComposition()

    @Test
    fun readerTrustSettingsReviewAndPersistPublicCa() =
        scenarios.readerTrustSettingsReviewAndPersistPublicCa()

    @Test
    fun newUnlockAttemptPromptsBiometricsOnceAfterLock() =
        scenarios.newUnlockAttemptPromptsBiometricsOnceAfterLock()

    @Test
    fun settingsConfirmsAndAppliesSigningProtectionChange() =
        scenarios.settingsConfirmsAndAppliesSigningProtectionChange()

    @Test
    fun credentialDetailsCanCopyAndDelete() =
        scenarios.credentialDetailsCanCopyAndDelete()

    @Test
    fun deleteFromCredentialsWhileAReviewIsActive() =
        scenarios.deleteFromCredentialsWhileAReviewIsActive()

    @Test
    fun successStatusCanBeDismissedFromTheFooter() =
        scenarios.successStatusCanBeDismissedFromTheFooter()
}
