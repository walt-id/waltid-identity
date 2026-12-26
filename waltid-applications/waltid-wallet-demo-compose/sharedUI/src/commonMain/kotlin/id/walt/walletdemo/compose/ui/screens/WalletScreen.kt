package id.walt.walletdemo.compose.ui.screens

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.unit.dp
import id.walt.walletdemo.compose.ui.components.WalletSection
import id.walt.walletdemo.compose.ui.components.WalletNavigationRow
import id.walt.walletdemo.compose.ui.components.WalletIcon
import id.walt.walletdemo.compose.ui.components.WalletSymbol
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.stringResource
import id.walt.walletdemo.compose.ui.components.SettingsNotice
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import id.walt.walletdemo.compose.logic.DemoBiometricAvailability
import id.walt.walletdemo.compose.logic.recoveryAvailability
import id.walt.walletdemo.compose.logic.WalletDemoController
import id.walt.walletdemo.compose.logic.WalletDemoTab
import id.walt.walletdemo.compose.logic.WalletDemoUiState
import id.walt.walletdemo.compose.logic.WalletSessionState
import id.walt.walletdemo.compose.logic.canDismissExternalFlow
import id.walt.walletdemo.compose.ui.SystemBackHandler
import id.walt.walletdemo.compose.ui.WalletReviewHost
import id.walt.walletdemo.compose.logic.isBusy
import id.walt.walletdemo.compose.ui.rememberAuthorizationRequestOpener

@Composable
internal fun WalletScreen(
    controller: WalletDemoController,
    state: WalletDemoUiState,
    onStartProximityPresentation: (() -> Unit)? = null,
    presentationContent: (@Composable () -> Unit)? = null,
    readerTrustSettingsContent: (@Composable () -> Unit)? = null,
    readerTrustPolicySummary: String? = null,
    onOpenSettings: () -> Unit = {},
    onResetWallet: () -> Unit = { controller.resetWallet() },
    onSignOut: (() -> Unit)? = null,
    resetWalletDescription: String? = null,
    allowWalletReset: Boolean = true,
    allowCredentialDelete: Boolean = true,
    serverSettingsContent: (@Composable () -> Unit)? = null,
) {
    val setup = state.session as? WalletSessionState.IdentitySetup
    if (setup != null) {
        IdentitySetupScreen(setup.setup, state.warning, controller::chooseIdentity, controller::resumeSigningIdentity, controller::cancelIdentity, controller::refreshIdentityChoices, progress = state.identityProgress,
            providerSetup = state.walletProviderSetup, onEditProvider = controller::editWalletProvider,
            biometricAvailability = state.biometricSigningAvailability?.recoveryAvailability(state.access.biometricAvailability)
                ?: DemoBiometricAvailability.Unavailable, biometricKind = state.access.biometricKind)
        return
    }
    if (state.session !is WalletSessionState.Ready) {
        WalletOpeningScreen((state.session as? WalletSessionState.Failed)?.message, controller::retryOpeningWallet)
        return
    }
    val openAuthorizationRequest = rememberAuthorizationRequestOpener()
    val history = id.walt.walletdemo.compose.ui.LocalWalletHistory.current
    val historyReturn = id.walt.walletdemo.compose.ui.LocalWalletHistoryReturn.current
    var showingHistory by remember(historyReturn, (state.session as WalletSessionState.Ready).did) { mutableStateOf(historyReturn?.position != null) }
    var focusHistoryClock by remember { mutableStateOf(false) }
    var showingSettings by rememberSaveable { mutableStateOf(false) }
    var showingScanner by rememberSaveable { mutableStateOf(false) }
    var detailsChrome by remember { mutableStateOf<CredentialDetailsChrome?>(null) }

    val reviewingSigning = state.selectedTab == WalletDemoTab.Receive && state.offerPreview?.awaitingSigning == true
    val returnHome: () -> Unit = {
        showingScanner = false
        if (state.externalFlow != null) controller.closeExternalFlow()
        else if (reviewingSigning) controller.declineOffer()
        else {
            controller.startNewReceiveFlow()
            controller.startNewPresentationFlow()
            controller.selectTab(WalletDemoTab.Credentials)
        }
    }
    val showingFlow = state.selectedTab != WalletDemoTab.Credentials && presentationContent == null
    val openingStatusNotice = state.statusNotificationOpened && state.externalFlow == null &&
        state.presentationReview == null && state.offerPreview == null && presentationContent == null && !state.isBusy
    LaunchedEffect(openingStatusNotice) {
        if (openingStatusNotice) {
            showingSettings = false
            showingScanner = false
            controller.selectTab(WalletDemoTab.Credentials)
        }
    }
    LaunchedEffect(state.externalFlow) {
        if (state.externalFlow != null) showingSettings = false
    }

    LaunchedEffect(state.authorizationRequestUrl) {
        state.authorizationRequestUrl?.let { authorizationUrl ->
            openAuthorizationRequest(authorizationUrl)
            controller.authorizationRequestOpened()
        }
    }

    if (showingHistory && history != null && state.externalFlow == null && !showingFlow && presentationContent == null) {
        history(null) { historyReturn?.save(null); focusHistoryClock = true; showingHistory = false }
        return
    }
    LaunchedEffect(state.externalFlow, showingFlow, presentationContent != null) {
        if (state.externalFlow != null || showingFlow || presentationContent != null) {
            historyReturn?.save(null)
            showingHistory = false
        }
    }
    if (showingSettings) {
        val ready = state.session as? WalletSessionState.Ready
        LaunchedEffect(ready?.did, ready?.keyId) {
            if (ready != null) controller.refreshIdentityDetails()
        }
        SettingsScreen(
            state = state,
            onShowDcApiPresentationPreviewChange = controller::setShowDcApiPresentationPreview,
            onProximityTransportProfileChange = onStartProximityPresentation?.let {
                controller::setProximityTransportProfile
            },
            onBack = { showingSettings = false },
            onIdentityAction = controller::performIdentityAction,
            onRefreshIdentityDetails = controller::refreshIdentityDetails,
            onLock = controller::lock,
            onResetWallet = onResetWallet,
            onSignOut = onSignOut,
            resetWalletDescription = resetWalletDescription,
            onRequestSigningProtectionChange = controller::requestSigningProtectionChange,
            onConfirmSigningProtectionChange = controller::confirmSigningProtectionChange,
            onCancelSigningProtectionChange = controller::cancelSigningProtectionChange,
            readerTrustSettingsContent = readerTrustSettingsContent,
            readerTrustPolicySummary = readerTrustPolicySummary,
            onProximityApprovalModeChange = onStartProximityPresentation?.let { controller::setProximityApprovalMode },
            allowWalletReset = allowWalletReset,
            serverSettingsContent = serverSettingsContent,
            walletAccessContent = { WalletAccessSettingsScreen(controller, state.access) },
            onCancelPinChange = controller::cancelPinChange,
            onDismissStatusMessage = controller::dismissCredentialStatusNotice,
            onUpdateProviderSession = controller::updateWalletProviderSession,
            onRepairProvider = controller::repairWalletProvider,
        )
        return
    }

    // Home remains mounted beneath scanner, review, result and nearby sheets.
    val collectionState = state.copy(selectedTab = WalletDemoTab.Credentials)
    Scaffold(
        modifier = if (showingScanner || showingFlow || presentationContent != null) Modifier.clearAndSetSemantics {} else Modifier,
        topBar = {
            val chrome = detailsChrome
            if (chrome != null) {
                CredentialDetailsTopBar(chrome)
            } else {
                Column {
                    WalletHeader(
                        state = collectionState,
                        onSettings = { onOpenSettings(); showingSettings = true },
                        onScan = { showingScanner = true },
                        onHistory = history?.let { { showingHistory = true } },
                        onReturnToHistoryClock = if (focusHistoryClock) ({ focusHistoryClock = false }) else null,
                        onShareNearby = onStartProximityPresentation?.let { start ->
                            {
                                controller.startNewPresentationFlow()
                                controller.selectTab(WalletDemoTab.Present)
                                start()
                            }
                        },
                    )
                    state.sharingSettingsError?.let { SettingsNotice(it, error = true) }
                }
            }
        },
    ) { contentPadding ->
        val modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .consumeWindowInsets(contentPadding)

        Column(modifier) {
            if (state.deferredCredentials.isNotEmpty() && detailsChrome == null) WalletSection(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                WalletNavigationRow(stringResource(Res.string.issuance_pending_count, state.deferredCredentials.size),
                    onClick = { controller.startNewReceiveFlow(); controller.selectTab(WalletDemoTab.Receive) },
                    icon = { WalletIcon(WalletSymbol.Receive, null) })
            }
            CredentialsTab(
                state = collectionState,
                loadCredential = controller::credentialDetails,
                onDeleteCredential = if (allowCredentialDelete) controller::deleteCredential else null,
                onDetailsChromeChange = { detailsChrome = it },
                onDetailsVisible = controller::checkCredentialStatusWhileViewingDetails,
                isVisible = !openingStatusNotice && !showingScanner && !showingFlow && presentationContent == null,
                onDismissStatus = controller::dismissStatus,
                onToggleStatusExpanded = controller::toggleStatusExpanded,
                onDismissStatusMessage = controller::dismissCredentialStatusNotice,
                onAcknowledgeStatusNotice = controller::acknowledgeCredentialStatusNotice,
                openStatusNoticeOnHome = openingStatusNotice && !showingFlow,
                onStatusNoticeOpenedOnHome = controller::credentialStatusNotificationOpenedOnHome,
                modifier = Modifier.weight(1f),
            )
        }
    }
    presentationContent?.invoke()
    if (showingScanner || showingFlow) WalletReviewHost(
        dismissEnabled = !showingFlow || (state.canDismissExternalFlow && !reviewingSigning),
        onDismiss = returnHome,
    ) {
        // Back can request a decline. The sheet stays mounted until the wallet confirms it.
        SystemBackHandler(enabled = reviewingSigning && state.canDismissExternalFlow, onBack = returnHome)
        if (showingFlow) WalletFlowScreen(controller, state, onClose = returnHome)
        else WalletScanScreen(onBack = returnHome, onOpen = { value, kind ->
            if (showingScanner) {
                controller.openResolvedLink(value, kind)
                showingScanner = false
            }
        })
    }
}
