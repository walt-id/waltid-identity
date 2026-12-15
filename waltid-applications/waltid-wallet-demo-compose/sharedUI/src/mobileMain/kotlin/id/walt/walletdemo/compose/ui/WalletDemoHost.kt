package id.walt.walletdemo.compose.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import id.walt.walletdemo.compose.logic.CredentialDetails
import id.walt.walletdemo.compose.logic.DemoReaderTrustSettingsController
import id.walt.walletdemo.compose.logic.WalletSessionState
import id.walt.walletdemo.compose.logic.WalletAuthState
import id.walt.walletdemo.compose.logic.toDemoIssuanceSession
import id.walt.walletdemo.compose.logic.WalletDemoController
import id.walt.walletdemo.compose.logic.WalletDemoProximityController
import id.walt.walletdemo.compose.logic.WalletDemoProximityUiState
import id.walt.walletdemo.compose.logic.WalletDemoTab
import id.walt.walletdemo.compose.logic.loadProximityCredentialDetails
import id.walt.walletdemo.compose.ui.resources.*
import id.walt.walletdemo.compose.ui.components.*
import id.walt.walletdemo.compose.ui.screens.SettingsDestination
import id.walt.walletdemo.compose.ui.screens.SettingsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

/** Mobile-only host that adds the shared proximity journey to the regular Compose demo. */
@Composable
fun WalletDemoHost(
    controller: WalletDemoController,
    proximityController: WalletDemoProximityController,
    readerTrustSettingsController: DemoReaderTrustSettingsController,
    branding: WalletDemoBranding = WalletDemoBranding(),
    migrationWallet: (suspend () -> id.walt.wallet2.mobile.Wallet)? = null,
    historyWalletId: String? = null,
) {
    val walletState by controller.state.collectAsState()
    val proximity by proximityController.state.collectAsState()
    val trustSettings by readerTrustSettingsController.state.collectAsState()
    val hostActions = rememberProximityHostActions()
    var showingConnectionOptions by rememberSaveable { mutableStateOf(false) }
    var hadNearbyTask by rememberSaveable { mutableStateOf(false) }
    var retainedNearbyState by remember { mutableStateOf<WalletDemoProximityUiState?>(null) }
    // Preserve the last live page while SDK cancellation publishes terminal/empty states.
    SideEffect {
        if (proximity.active && !proximity.closing && walletState.auth is WalletAuthState.Unlocked) retainedNearbyState = proximity
    }
    val showingNearbySheet = proximity.active || retainedNearbyState != null
    val displayedProximity = if (proximity.active && !proximity.closing) proximity else retainedNearbyState ?: proximity
    val closingNearbySheet = proximity.closing || !proximity.active
    LaunchedEffect(showingNearbySheet) { controller.setExternalCredentialStatusReviewActive(showingNearbySheet) }
    LaunchedEffect(proximity.active) {
        if (proximity.active) hadNearbyTask = true
        else if (hadNearbyTask) {
            hadNearbyTask = false
            if (walletState.externalFlow == null && walletState.presentationReview == null && !walletState.presentationCompleted) {
                controller.startNewPresentationFlow()
                controller.selectTab(WalletDemoTab.Credentials)
            }
        }
    }
    LaunchedEffect(proximity.canChangeConnectionOptions) {
        if (proximity.active && !proximity.closing && !proximity.canChangeConnectionOptions) showingConnectionOptions = false
    }
    val credentials = (walletState.session as? WalletSessionState.Ready)?.credentials.orEmpty()
    val historyReturn = rememberWalletHistoryReturn(historyWalletId, (walletState.session as? WalletSessionState.Ready)
        ?.takeIf { walletState.auth is WalletAuthState.Unlocked }?.keyId)
    val credentialIds = if (showingNearbySheet) displayedProximity.displayedCredentialIds else emptySet()
    val displayedReview = displayedProximity.displayedReview
    val credentialDetailsById by key(controller, displayedReview?.reviewId, credentialIds) {
        produceState<Map<String, CredentialDetails>?>(null) {
            value = withContext(Dispatchers.Default) {
                displayedReview?.let { loadProximityCredentialDetails(it, credentialIds, controller::credentialDetails) }.orEmpty()
            }
        }
    }
    val qrVisible = walletState.selectedTab == WalletDemoTab.Present &&
        proximity.qrVisible
    val latestWalletState by rememberUpdatedState(walletState)
    val latestProximity by rememberUpdatedState(proximity)
    val latestDisplayedProximity by rememberUpdatedState(displayedProximity)
    val latestClosingNearbySheet by rememberUpdatedState(closingNearbySheet)
    val latestDetails by rememberUpdatedState(credentialDetailsById)

    ProximityPlatformSessionEffect(
        active = proximity.active && (!proximity.isTerminal || proximity.preparingApproval),
        qrVisible = qrVisible,
        nfcReviewVisible = proximity.review != null,
        onInterrupted = proximityController::handleLifecycleInterruption,
    )
    LaunchedEffect(walletState.auth, proximity.active) {
        if (walletState.auth !is WalletAuthState.Unlocked) {
            retainedNearbyState = null
            showingConnectionOptions = false
            if (proximity.active) proximityController.dismiss()
        }
    }
    LaunchedEffect(walletState.selectedTab, proximity.active) {
        if (proximity.active && walletState.selectedTab != WalletDemoTab.Present) proximityController.cancel()
    }
    LaunchedEffect(walletState.proximityApprovalMode, walletState.proximityTransportProfile) {
        proximityController.refreshPreferences()
    }
    val migrationContent: WalletMigrationDestination? = if (migrationWallet == null) null else { onRestored, close ->
        WalletMigrationScreen(migrationWallet, onRestored, close,
            onChanged = controller::refreshCredentialsFromStore,
            onIssuance = { session -> controller.reviewMigrationIssuance(session.toDemoIssuanceSession()); close() },
            onDeferred = { id -> controller.resumeDeferredCredential(id); close() })
    }
    val history: WalletHistoryDestination? = migrationWallet?.let { open ->
        { close -> WalletHistoryScreen(open, credentials, close, onCredentialsChanged = controller::refreshCredentialsFromStore) }
    }
    val requestHistory: WalletRequestHistoryDestination? = migrationWallet?.let { open ->
        { id, close -> WalletHistoryScreen(open, credentials, close, initialEntry = id) }
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalWalletMigration provides migrationContent,
        LocalWalletHistory provides history, LocalWalletRequestHistory provides requestHistory, LocalWalletHistoryReturn provides historyReturn) {
    WalletDemoAppHost(
        controller = controller,
        branding = branding,
        onStartProximityPresentation = (proximityController::start).takeUnless { trustSettings.loading },
        onResetWallet = { historyReturn?.save(null); controller.resetWallet { proximityController.closeAndAwait() } },
        presentationContent = if (showingNearbySheet) {
            {
                WalletReviewHost(proximity.canClose, proximityController::requestClose,
                    sheetVisible = proximity.active,
                    onSheetHidden = {
                        if (!latestProximity.active) {
                            retainedNearbyState = null
                            showingConnectionOptions = false
                        }
                    },
                ) {
                    val sheetMotion = rememberWalletSheetNavigationMotion()
                    val pages = listOf("nearby") + if (showingConnectionOptions) listOf("options") else emptyList()
                    val closingLabel = stringResource(Res.string.proximity_terminating)
                    Box {
                        Column(Modifier.fillMaxWidth()
                            .then(if (closingNearbySheet) Modifier.clearAndSetSemantics {
                                contentDescription = closingLabel
                                liveRegion = LiveRegionMode.Polite
                            } else Modifier)) {
                            WalletScreenHeader(if (showingConnectionOptions) stringResource(Res.string.settings_connection) else "Share nearby",
                                leading = if (showingConnectionOptions) ({
                                    WalletHeaderButton({ if (!closingNearbySheet) showingConnectionOptions = false },
                                        Modifier.testTag(WalletUiTestTags.SettingsBack), enabled = !closingNearbySheet) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.settings_back))
                                    }
                                }) else null,
                            ) {
                                WalletHeaderButton(proximityController::requestClose, enabled = !closingNearbySheet && displayedProximity.canClose,
                                    modifier = Modifier.testTag(if (showingConnectionOptions) "wallet.sheet.close" else WalletUiTestTags.ProximityCancel)) {
                                    if (closingNearbySheet) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                    else WalletIcon(WalletSymbol.Decline, "Close nearby sharing")
                                }
                            }
                            NavDisplay(pages, Modifier.weight(1f, fill = false).fillMaxWidth(),
                                onBack = { if (!latestClosingNearbySheet) showingConnectionOptions = false }, entryDecorators = emptyList(),
                                sizeTransform = walletNavigationSizeTransform(reduceMotion = true),
                                transitionSpec = { sheetMotion(true) },
                                popTransitionSpec = { sheetMotion(false) },
                                predictivePopTransitionSpec = { _ -> sheetMotion(false) },
                            ) { page ->
                                NavEntry(page) {
                                    val walletState = latestWalletState
                                    val proximity = latestDisplayedProximity
                                    val closing = latestClosingNearbySheet
                                    val credentialDetailsById = latestDetails
                                    if (page == "options") SettingsScreen(
                                        state = walletState,
                                        initialDestination = SettingsDestination.Connection,
                                        onBack = { if (!closing) showingConnectionOptions = false },
                                        onShowDcApiPresentationPreviewChange = controller::setShowDcApiPresentationPreview,
                                        onProximityTransportProfileChange = controller::setProximityTransportProfile,
                                        onIdentityAction = controller::performIdentityAction,
                                        onRefreshIdentityDetails = controller::refreshIdentityDetails,
                                        onLock = controller::lock,
                                        onResetWallet = { controller.resetWallet { proximityController.closeAndAwait() } },
                                        onRequestSigningProtectionChange = controller::requestSigningProtectionChange,
                                        onConfirmSigningProtectionChange = controller::confirmSigningProtectionChange,
                                        onCancelSigningProtectionChange = controller::cancelSigningProtectionChange,
                                        onClose = proximityController::requestClose,
                                        closeEnabled = !closing && proximity.canClose,
                                        showHeader = false,
                                    ) else {
                                        WalletDemoProximityScreen(
                                            headerOwnsClose = true,
                                            state = proximity.copy(approvalMode = walletState.proximityApprovalMode),
                                            credentialDetailsById = credentialDetailsById,
                                            credentialSummaries = (walletState.session as? WalletSessionState.Ready)?.credentials.orEmpty(),
                                            hostActions = hostActions.executor,
                                            hostActionForDisplay = hostActions::displayedAction,
                                            onSelectCredential = proximityController::selectCredential,
                                            onToggleElement = proximityController::toggleElement,
                                            onContinueAfterResponseChange = proximityController::setContinueAfterResponse,
                                            onApprove = { revisions, reviewed -> proximityController.approve(revisions, reviewed) },
                                            onDecline = proximityController::decline,
                                            onRetry = proximityController::retryPrerequisites,
                                            onRemediate = proximityController::remediate,
                                            onCancel = proximityController::requestClose,
                                            onDismiss = proximityController::requestClose,
                                            onRestart = proximityController::restart,
                                            onShowEngagement = proximityController::showEngagement,
                                            onContinueWithAvailableConnection = proximityController::continueWithAvailableConnection,
                                            onApprovalModeChange = controller::setProximityApprovalMode,
                                            onConnectionOptions = ({ showingConnectionOptions = true }).takeIf {
                                                proximity.canChangeConnectionOptions || proximity.refreshingEngagement
                                            },
                                            onReviewRecentRequest = { proximityController.reviewRecentRequest() },
                                        )
                                    }
                                }
                            }
                        }
                        if (closingNearbySheet) Box(Modifier.matchParentSize().pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        })
                    }
                }
            }
        } else null,
        readerTrustPolicySummary = stringResource(if (trustSettings.needsRecovery || trustSettings.loading) Res.string.settings_unavailable
            else if (trustSettings.settings.readerPolicy == id.walt.wallet2.mobile.proximity.ProximityReaderPolicy.RequireTrusted)
            Res.string.reader_trust_require_a_trusted_reader else Res.string.reader_trust_allow_anonymous_or_untrusted_readers),
        readerTrustSettingsContent = {
            DemoReaderTrustSettings(
                controller = readerTrustSettingsController,
            )
        },
    )
    }
}
