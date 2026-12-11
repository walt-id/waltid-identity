package id.walt.walletdemo.compose.logic

data class WalletDemoUiState(
    val credentialStatuses: WalletDemoCredentialStatuses = WalletDemoCredentialStatuses(readState = WalletDemoStatusReadState.Loading),
    val credentialStatusContext: Long = 0,
    val automaticCredentialStatusChecks: Boolean = true,
    val statusNotificationOpened: Boolean = false,
    val backgroundStatusChecks: Boolean? = null,
    val backgroundStatusSchedulingAvailable: Boolean = true,
    val savingBackgroundStatus: Boolean = false,
    val backgroundStatusSaveFailed: Boolean = false,
    val checkingCredentialStatuses: Boolean = false,
    val presentationStatusRefresh: WalletDemoReviewStatusRefresh? = null,
    val credentialStatusSummary: WalletDemoStatusRefreshSummary? = null,
    val credentialStatusBatchError: String? = null,
    val credentialStatusError: String? = null,
    val credentialStatusNotice: String? = null,
    val access: WalletAccessState = WalletAccessState(),
    val identityDetails: WalletDemoIdentityDetailsState = WalletDemoIdentityDetailsState.Loading,
    val identityProgress: String? = null,
    val identityError: String? = null,
    val session: WalletSessionState = WalletSessionState.NotBootstrapped,
    val signingProtectionMode: WalletDemoSigningProtectionMode = WalletDemoSigningProtectionMode.Optional,
    val selectedSigningProtection: WalletDemoSigningProtection = WalletDemoSigningProtection.Biometric,
    val biometricSigningAvailability: WalletDemoSigningProtectionAvailability? = null,
    val signingProtectionWarning: String? = null,
    val pendingSigningProtectionChange: WalletDemoSigningProtection? = null,
    val signingProtectionReprovisionTarget: WalletDemoSigningProtection? = null,
    val isChangingSigningProtection: Boolean = false,
    val signingProtectionError: String? = null,
    val operation: WalletOperationState = WalletOperationState.Idle,
    val selectedTab: WalletDemoTab = WalletDemoTab.Credentials,
    val externalFlow: WalletExternalFlow? = null,
    val incomingLinkNotice: String? = null,
    val requestDrafts: WalletRequestDrafts = WalletRequestDrafts(),
    val offerPreview: WalletDemoOfferPreview? = null,
    val issuanceCopyCounts: Map<String, Int> = emptyMap(),
    val authorizationRequestUrl: String? = null,
    val deferredCredentials: List<WalletDemoDeferredCredential> = emptyList(),
    val issuanceReceipt: WalletDemoIssuanceReceipt? = null,
    val lastReceivedCredentialIds: List<String> = emptyList(),
    val receiveCompleted: Boolean = false,
    val receiveNavigationResetKey: Int = 0,
    val presentationReview: WalletDemoPresentationPreviewResult? = null,
    val selectedPresentationCredentialOptions: Set<WalletDemoPresentationCredentialSelection> = emptySet(),
    val selectedPresentationDisclosureOptions: Set<WalletDemoPresentationDisclosureSelection> = emptySet(),
    val paymentReview: WalletDemoPaymentReview = WalletDemoPaymentReview.NotRequired,
    val claimReview: WalletDemoClaimReview = WalletDemoClaimReview.Legacy,
    val presentationCompleted: Boolean = false,
    val presentationNavigationResetKey: Int = 0,
    val warning: String? = null,
    val pendingPresentationContinuation: WalletDemoPendingPresentationContinuation? = null,
    val statusDismissedKey: String? = null,
    val statusExpanded: Boolean = false,
    val statusOccurrenceId: Long = 0,
    val sharingSettingsError: String? = null,
    val showDcApiPresentationPreview: Boolean = true,
    val proximityTransportProfile: WalletDemoProximityTransportProfile =
        WalletDemoProximityTransportProfile.Default,
    val proximityApprovalMode: WalletDemoProximityApprovalMode = WalletDemoProximityApprovalMode.AskEachTime,
    val pinLockEnabled: Boolean = true,
    val walletProviderSetup: WalletDemoProviderSetup? = null,
    val walletProvider: WalletDemoProviderDescriptor? = null,
) {
    val auth: WalletAuthState get() = access.auth
    val isAuthenticating: Boolean get() = access.isBusy
    val biometricUnlockAvailable: Boolean get() = access.biometricAvailable
    val identityBusy: Boolean get() = identityProgress != null

    val presentationPreview: WalletDemoPresentationPreview?
        get() = (presentationReview as? WalletDemoPresentationPreviewResult.Ready)?.preview

    val presentationError: WalletDemoPresentationError?
        get() = (presentationReview as? WalletDemoPresentationPreviewResult.Invalid)?.error
}

fun WalletDemoUiState.receivedCredentials(): List<WalletDemoCredential> {
    val ready = session as? WalletSessionState.Ready ?: return emptyList()
    val credentialsById = ready.credentials.associateBy { it.id }
    return lastReceivedCredentialIds.mapNotNull { id -> credentialsById[id] }
}

fun WalletDemoUiState.missingReceivedCredentialIds(): Set<String> {
    val available = (session as? WalletSessionState.Ready)?.credentials.orEmpty().map { it.id }.toSet()
    return lastReceivedCredentialIds.toSet() - available
}

fun WalletDemoUiState.issuanceReceiptComplete(): Boolean =
    issuanceReceipt?.let { it.problem == null && it.detailsError == null && it.pendingIds.isEmpty() } == true &&
        lastReceivedCredentialIds.isNotEmpty() && missingReceivedCredentialIds().isEmpty()

fun WalletDemoUiState.presentationCredentialSelectionComplete(): Boolean =
    presentationPreview?.hasCompleteCredentialSelection(selectedPresentationCredentialOptions) == true

internal fun resolvedReceivedCredentialIds(
    returnedCredentialIds: List<String>,
    previousCredentials: List<WalletDemoCredential>,
    refreshedCredentials: List<WalletDemoCredential>,
): List<String> {
    if (returnedCredentialIds.isNotEmpty()) return returnedCredentialIds.distinct()

    val previousIds = previousCredentials.map { it.id }.toSet()
    val newCredentialIds = refreshedCredentials
        .map { it.id }
        .filterNot { id -> id in previousIds }
    return newCredentialIds.ifEmpty { returnedCredentialIds }
}
