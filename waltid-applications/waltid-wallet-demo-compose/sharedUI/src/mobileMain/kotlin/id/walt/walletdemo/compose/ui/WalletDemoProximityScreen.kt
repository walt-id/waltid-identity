package id.walt.walletdemo.compose.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import id.walt.wallet2.mobile.proximity.ProximityActionType
import id.walt.wallet2.mobile.proximity.ProximityElementReference
import id.walt.wallet2.mobile.proximity.ProximityEngagementMethod
import id.walt.wallet2.mobile.proximity.ProximityRemediationAction
import id.walt.wallet2.mobile.proximity.ProximityReview
import id.walt.wallet2.mobile.proximity.ProximityReviewReason
import id.walt.wallet2.mobile.proximity.ProximityState
import id.walt.wallet2.mobile.proximity.legalActions
import id.walt.walletdemo.compose.logic.toCardDisplayData
import id.walt.walletdemo.compose.logic.WalletDemoCredential
import id.walt.walletdemo.compose.logic.CredentialDetails
import id.walt.walletdemo.compose.logic.WalletDemoProximityApprovalMode
import id.walt.walletdemo.compose.logic.WalletDemoProximityHostActionExecutor
import id.walt.walletdemo.compose.logic.WalletDemoProximityUiState
import id.walt.walletdemo.compose.ui.components.MetadataDisclosure
import id.walt.walletdemo.compose.ui.components.ReviewActionPresentation
import id.walt.walletdemo.compose.ui.components.ReviewScaffold
import id.walt.walletdemo.compose.ui.components.SharingActionsRow
import id.walt.walletdemo.compose.ui.components.ReviewChangedNotice
import id.walt.walletdemo.compose.ui.components.rememberSharingSubmission
import androidx.compose.runtime.CompositionLocalProvider
import id.walt.walletdemo.compose.ui.components.WalletAction
import id.walt.walletdemo.compose.ui.components.WalletActions
import id.walt.walletdemo.compose.ui.components.WalletFooter
import id.walt.walletdemo.compose.ui.components.WalletSymbol
import id.walt.walletdemo.compose.ui.components.rememberSuccessDismissal
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.pluralStringResource
import id.walt.walletdemo.compose.ui.components.LocalCredentialStatusUi
import id.walt.walletdemo.compose.ui.components.ReviewCredentialStatus

@Composable
internal fun WalletDemoProximityScreen(
    state: WalletDemoProximityUiState,
    credentialDetailsById: Map<String, CredentialDetails>?,
    hostActions: WalletDemoProximityHostActionExecutor,
    hostActionForDisplay: (ProximityRemediationAction) ->
        ProximityRemediationAction = { it },
    onSelectCredential: (Int, String) -> Unit,
    onToggleElement: (Int, ProximityElementReference) -> Unit,
    onContinueAfterResponseChange: (Boolean) -> Unit,
    onApprove: (Map<String, String>, WalletDemoProximityUiState) -> Unit,
    onDecline: () -> Unit,
    onRetry: () -> Unit,
    onRemediate: (ProximityRemediationAction, WalletDemoProximityHostActionExecutor) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onRestart: () -> Unit,
    onShowEngagement: (ProximityEngagementMethod) -> Unit = {},
    onContinueWithAvailableConnection: () -> Unit = {},
    onApprovalModeChange: (WalletDemoProximityApprovalMode) -> Unit = {},
    onReviewRecentRequest: () -> Unit = {},
    onConnectionOptions: (() -> Unit)? = null,
    credentialSummaries: List<WalletDemoCredential> = emptyList(),
    headerOwnsClose: Boolean = false,
    fillViewport: Boolean = !LocalWalletSheet.current,
) {
    val sessionState = state.sessionState
    val terminal = state.isTerminal
    val canCancel = !state.closing && !terminal && (
        sessionState == null || ProximityActionType.Cancel in sessionState.legalActions
    )
    val screenTitle = stringResource(Res.string.proximity_in_person_title)
    SystemBackHandler(
        enabled = !state.closing && state.review == null && (terminal || canCancel),
    ) {
        if (terminal) onDismiss() else onCancel()
    }

    val statusContext = LocalCredentialStatusUi.current
    CompositionLocalProvider(LocalCredentialStatusUi provides statusContext.copy(check = null, reviewRefresh = null)) {
    Column(
        modifier = Modifier
            .then(if (fillViewport) Modifier.fillMaxSize() else Modifier.fillMaxWidth())
            .then(rememberSuccessDismissal(key = sessionState ?: "nearby-preparing",
                enabled = sessionState is ProximityState.Completed && !sessionState.declined && sessionState.receipt != null
                    && state.sentResponses <= 1 && !state.deliveryUncertain
                    && !state.closing && state.actionError == null && state.hostActionInProgress == null,
                onDone = onDismiss))
            .testTag(WalletUiTestTags.ProximityScreen)
            .semantics { paneTitle = screenTitle },
    ) {
        val review = state.review
        if (state.closing) {
            ReviewScaffold { ProximityProgressContent(stringResource(Res.string.proximity_terminating)) }
        } else if (review != null) {
            WalletDemoProximityReview(
                state = state,
                review = review,
                credentialDetailsById = credentialDetailsById.orEmpty(),
                credentialSummaries = credentialSummaries,
                selectedDetailsUnavailable = credentialDetailsById != null &&
                    state.selections.any { it.credentialId !in credentialDetailsById },
                onSelectCredential = onSelectCredential,
                onToggleElement = onToggleElement,
                onContinueAfterResponseChange = onContinueAfterResponseChange,
                onApprove = { onApprove(it, state) },
                onDecline = onDecline,
                onCancel = onCancel,
                onRestart = onRestart,
                headerOwnsClose = headerOwnsClose,
            )
        } else if (state.showsEngagement) {
            val showsFooter = (canCancel && !headerOwnsClose) || state.actionError != null
            Box(Modifier.weight(1f, fill = fillViewport)
                .then(if (showsFooter) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)))
                .padding(horizontal = 20.dp, vertical = 8.dp)) {
                ProximityEngagementContent(state, credentialDetailsById.orEmpty(), onShowEngagement, onApprovalModeChange, onConnectionOptions,
                    fillViewport = fillViewport)
            }
            if (showsFooter) {
                WalletFooter(feedback = state.actionError?.let { error -> { ProximityErrorCard(error) } },
                    actions = if (canCancel && !headerOwnsClose) ({ ProximityCancelAction(onCancel) }) else null)
            }
        } else {
            ReviewScaffold(
                feedback = state.actionError?.takeUnless { state.deliveryUncertain || it == (sessionState as? ProximityState.Failed)?.error }
                    ?.let { error -> { ProximityErrorCard(error) } },
                actions = {
                    when {
                        canCancel && !headerOwnsClose -> ProximityCancelAction(onCancel)
                        state.isTerminal -> ProximityOutcomeActions(state, hostActionForDisplay,
                            onRemediate = { onRemediate(it, hostActions) }, onDismiss = onDismiss,
                            onRestart = onRestart, onReviewRecentRequest = onReviewRecentRequest)
                    }
                },
            ) {
                if (state.deliveryUncertain) {
                    ProximityTerminalContent(stringResource(Res.string.proximity_delivery_uncertain_title), stringResource(Res.string.proximity_delivery_uncertain))
                    EarlierResponses(state)
                    return@ReviewScaffold
                }
                onConnectionOptions?.let { options ->
                    id.walt.walletdemo.compose.ui.components.WalletSection {
                        id.walt.walletdemo.compose.ui.components.WalletNavigationRow("Connection options", options, Modifier.testTag("proximity-connection-options"))
                    }
                }
                state.preparedSharing?.takeIf { sessionState is ProximityState.CheckingPrerequisites ||
                    sessionState is ProximityState.Preparing || sessionState is ProximityState.EngagementReady ||
                    sessionState is ProximityState.Connecting || sessionState is ProximityState.AwaitingRequest }?.let {
                    ProximityPreparedSharingSummary(it, credentialDetailsById.orEmpty())
                }
                when (sessionState) {
                    null -> ProximityProgressContent(stringResource(Res.string.proximity_checking_device))
                    is ProximityState.CheckingPrerequisites -> ProximityPrerequisiteContent(
                        capabilities = sessionState.capabilities,
                        hostActionInProgress = state.hostActionInProgress,
                        hostActionForDisplay = hostActionForDisplay,
                        onRetry = onRetry,
                        onContinueWithAvailableConnection = onContinueWithAvailableConnection,
                        onRemediate = { onRemediate(it, hostActions) },
                    )
                    is ProximityState.Preparing ->
                        ProximityProgressContent(stringResource(Res.string.proximity_preparing))
                    is ProximityState.EngagementReady -> Unit // Uses the bounded engagement layout above.
                    is ProximityState.Connecting -> ProximityProgressContent(stringResource(Res.string.proximity_reader_detected))
                    is ProximityState.AwaitingRequest ->
                        ProximityProgressContent(stringResource(Res.string.proximity_awaiting_request))
                    is ProximityState.ReviewRequired, is ProximityState.PreparationRequired -> Unit
                    is ProximityState.AuthorizingHolderKey ->
                        ProximityProgressContent(stringResource(Res.string.proximity_authenticating))
                    is ProximityState.SendingResponse ->
                        ProximityProgressContent(stringResource(Res.string.proximity_send_response))
                    is ProximityState.AwaitingNextRequest ->
                        ProximityProgressContent(stringResource(Res.string.proximity_awaiting_next_request))
                    is ProximityState.Terminating ->
                        ProximityProgressContent(stringResource(Res.string.proximity_terminating))
                    is ProximityState.Completed -> ProximityTerminalContent(
                        title = stringResource(if (sessionState.declined) Res.string.proximity_declined_title else Res.string.proximity_presentation_complete),
                        message = stringResource(if (sessionState.declined) Res.string.proximity_declined_message else Res.string.proximity_presentation_complete_message),
                    ) {
                        sessionState.receipt?.let {
                            ProximitySharingReceiptContent(it.review, it.submission, it.approvalTiming, it.completedAt, credentialDetailsById.orEmpty())
                        }
                    }
                    is ProximityState.NoData -> ProximityTerminalContent(
                        title = stringResource(Res.string.proximity_unsatisfied_title),
                        message = stringResource(Res.string.proximity_declined_message),
                        details = { ProximityUnsatisfiedRequestContent(sessionState.unsatisfiedRequest) },
                    )
                    ProximityState.Cancelled -> if (state.sentResponses > 0) {
                        ProximityTerminalContent(
                            title = stringResource(Res.string.proximity_stopped_waiting_title),
                            message = stringResource(Res.string.proximity_stopped_waiting_message),
                        )
                    } else {
                        ProximityTerminalContent(
                            title = stringResource(Res.string.proximity_cancelled_title),
                            message = stringResource(Res.string.proximity_cancelled_message),
                        )
                    }
                    is ProximityState.Failed -> ProximityFailedContent(sessionState.error)
                }
                EarlierResponses(state)
                state.connectedRoute?.let { ProximityConnectionDetails(it) }
            }
        }
    }
    }
}

@Composable
private fun WalletDemoProximityReview(
    state: WalletDemoProximityUiState,
    review: ProximityReview,
    credentialDetailsById: Map<String, CredentialDetails>,
    credentialSummaries: List<WalletDemoCredential>,
    selectedDetailsUnavailable: Boolean,
    onSelectCredential: (Int, String) -> Unit,
    onToggleElement: (Int, ProximityElementReference) -> Unit,
    onContinueAfterResponseChange: (Boolean) -> Unit,
    onApprove: (Map<String, String>) -> Unit,
    onDecline: () -> Unit,
    onCancel: () -> Unit,
    onRestart: () -> Unit,
    modifier: Modifier = Modifier,
    headerOwnsClose: Boolean = false,
) {
    SystemBackHandler(enabled = true, onBack = onCancel)
    val expired = (state.sessionState as? ProximityState.PreparationRequired)?.plan?.isExpired == true
    val submitLabel = if (state.preparingApproval) stringResource(Res.string.proximity_approve_and_prepare) else null
    val submission = rememberSharingSubmission(
        enabled = state.pendingReviewId == null && !expired,
        selectionComplete = state.canApprove && state.selections.all { it.credentialId in credentialDetailsById },
        reviewKey = listOf(review, state.selections, state.continueAfterResponse, state.preparingApproval),
        onSubmit = onApprove, presentation = ReviewActionPresentation.Proximity, submitLabelOverride = submitLabel,
        credentialStatuses = state.selections.distinctBy { it.credentialId }.map { selected ->
            val summary = credentialDetailsById[selected.credentialId]?.toCardDisplayData()
            val option = review.documents.flatMap { it.credentialOptions }.firstOrNull { it.credentialId == selected.credentialId }
            ReviewCredentialStatus(selected.credentialId, summary?.title ?: option?.label?.takeIf { it.isNotBlank() } ?: "Credential",
                summary?.issuer ?: option?.issuer, LocalCredentialStatusUi.current.snapshot.credentials[selected.credentialId])
        },
    )
    ReviewScaffold(
        modifier = modifier,
        feedback = state.actionError?.let { error -> { ProximityErrorCard(error) } },
        actions = {
            if (expired) {
                WalletActions(
                    primary = WalletAction(stringResource(Res.string.proximity_refresh_request),
                        onClick = onRestart,
                        testTag = WalletUiTestTags.ProximityApprove),
                    secondary = if (headerOwnsClose) null else WalletAction(stringResource(Res.string.proximity_cancel), onCancel,
                        testTag = WalletUiTestTags.ProximityCancel),
                )
            } else SharingActionsRow(
                submission = submission,
                enabled = state.pendingReviewId == null,
                onCancel = onCancel,
                onReject = onDecline.takeUnless { state.preparingApproval },
                presentation = ReviewActionPresentation.Proximity,
                showCancelWithReject = !headerOwnsClose,
                showCancel = !state.preparingApproval || !headerOwnsClose,
                submitLabelOverride = submitLabel,
            )
        },
    ) {
        EarlierResponses(state)
        ReviewChangedNotice(submission)
        if (selectedDetailsUnavailable) {
            Text(stringResource(Res.string.credential_details_unavailable), color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        val reason = when (val current = state.sessionState) {
            is ProximityState.ReviewRequired -> current.reason
            is ProximityState.PreparationRequired -> current.reason
            else -> null
        }
        if (reason == ProximityReviewReason.PreparedSharingChanged) {
            Text(stringResource(Res.string.proximity_prepared_request_changed), color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
        }
        if (state.preparingApproval) {
            Text(stringResource(Res.string.proximity_review_before_reconnect), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(Res.string.proximity_nothing_shared_prepare))
        }
        ProximityReviewContent(
            review = review,
            selections = state.selections,
            credentialSummaries = credentialSummaries,
            credentialDetailsById = credentialDetailsById,
            continueAfterResponse = state.continueAfterResponse,
            onSelectCredential = onSelectCredential,
            onToggleElement = onToggleElement,
            onContinueAfterResponseChange = onContinueAfterResponseChange,
            allowContinuation = !state.preparingApproval,
            enabled = state.pendingReviewId == null,
        )
        (state.sessionState as? ProximityState.PreparationRequired)?.plan?.let { plan ->
            MetadataDisclosure(title = stringResource(Res.string.proximity_reader_certificate), initiallyExpanded = false) {
                Text(plan.readerCertificateSha256, style = MaterialTheme.typography.bodySmall)
            }
        }
        state.connectedRoute?.let { ProximityConnectionDetails(it) }
    }
}

@Composable
private fun ProximityCancelAction(onCancel: () -> Unit) {
    WalletActions(secondary = WalletAction(stringResource(Res.string.proximity_cancel), onCancel,
        testTag = WalletUiTestTags.ProximityCancel))
}

@Composable
private fun EarlierResponses(state: WalletDemoProximityUiState) {
    val finalReceipt = (state.sessionState as? ProximityState.Completed)?.receipt
    val earlier = state.sentResponses - if (finalReceipt != null && !state.deliveryUncertain) 1 else 0
    if (earlier > 0) Text(pluralStringResource(Res.plurals.proximity_previous_sends, earlier, earlier))
}
