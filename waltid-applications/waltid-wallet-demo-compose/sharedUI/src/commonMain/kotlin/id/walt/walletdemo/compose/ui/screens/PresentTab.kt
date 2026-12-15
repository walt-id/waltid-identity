package id.walt.walletdemo.compose.ui.screens

import id.walt.walletdemo.compose.ui.LocalWalletRequestHistory
import id.walt.walletdemo.compose.ui.LocalWalletSheet
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import id.walt.walletdemo.compose.logic.WalletDemoClaimReview
import id.walt.walletdemo.compose.logic.WalletDemoPresentationCredentialSelection
import id.walt.walletdemo.compose.logic.WalletDemoPresentationDisclosureSelection
import id.walt.walletdemo.compose.logic.WalletDemoUiState
import id.walt.walletdemo.compose.logic.WalletDemoPresentationSubmission
import id.walt.walletdemo.compose.logic.WalletDemoReviewStatusRefresh
import id.walt.walletdemo.compose.logic.presentationSubmission
import id.walt.walletdemo.compose.logic.presentationCredentialSelectionComplete
import id.walt.walletdemo.compose.logic.presentationPreviewActionEnabled
import id.walt.walletdemo.compose.logic.presentationReviewEnabled
import id.walt.walletdemo.compose.logic.toSharingReview
import id.walt.walletdemo.compose.logic.isPaymentTransaction
import id.walt.walletdemo.compose.logic.canConfirm
import id.walt.walletdemo.compose.ui.WalletUiTestTags
import id.walt.walletdemo.compose.ui.components.PresentationErrorSection
import id.walt.walletdemo.compose.ui.components.ReviewScaffold
import id.walt.walletdemo.compose.ui.components.SharingActionsRow
import id.walt.walletdemo.compose.ui.components.LocalCredentialStatusUi
import id.walt.walletdemo.compose.ui.components.ReviewChangedNotice
import id.walt.walletdemo.compose.ui.components.rememberSharingSubmission
import id.walt.walletdemo.compose.ui.components.SharingReviewSection
import id.walt.walletdemo.compose.ui.components.selectedReviewStatuses
import id.walt.walletdemo.compose.ui.components.rememberSharingInformation

@Composable
internal fun PresentTab(
    state: WalletDemoUiState,
    onPreview: () -> Unit,
    onToggleCredential: (WalletDemoPresentationCredentialSelection) -> Unit,
    onToggleDisclosures: (Set<WalletDemoPresentationDisclosureSelection>) -> Unit,
    onSubmit: (WalletDemoPresentationSubmission) -> Unit,
    onReject: () -> Unit,
    onCancel: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    fillViewport: Boolean = !LocalWalletSheet.current,
    feedback: (@Composable () -> Unit)? = null,
    onRetryClaimReview: () -> Unit = {},
) {
    val preview = state.presentationPreview
    val error = state.presentationError

    if (state.presentationCompleted) {
        val result = state.operation
        val dismissal = id.walt.walletdemo.compose.ui.components.rememberSuccessDismissal(
            state.presentationNavigationResetKey, result is id.walt.walletdemo.compose.logic.WalletOperationState.Succeeded,
            onDone)
        ReviewScaffold(modifier = modifier.then(dismissal).testTag("wallet.presentationResult"), fillViewport = fillViewport,
            actions = { id.walt.walletdemo.compose.ui.components.WalletActions(
                id.walt.walletdemo.compose.ui.components.WalletAction("Done", onDone, testTag = "wallet.presentationDone")) }) {
            Text(when (result) {
                is id.walt.walletdemo.compose.logic.WalletOperationState.Succeeded -> result.message
                is id.walt.walletdemo.compose.logic.WalletOperationState.Failed -> result.message
                else -> "The sharing operation has ended."
            }, modifier = Modifier.testTag("wallet.presentationResultMessage"), style = MaterialTheme.typography.bodyLarge,
                color = if (result is id.walt.walletdemo.compose.logic.WalletOperationState.Failed)
                    MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
        return
    }
    if (state.pendingPresentationContinuation != null) {
        ReviewScaffold(modifier = modifier, fillViewport = fillViewport) {
            Text("Finishing the response…", style = MaterialTheme.typography.bodyLarge)
        }
        return
    }

    if (preview != null) {
        val information by rememberSharingInformation(preview.credentialOptions, state.claimReview is WalletDemoClaimReview.Legacy)
        val statuses = LocalCredentialStatusUi.current
        val reviewedStatuses = (state.claimReview as? WalletDemoClaimReview.Ready)?.review?.retained?.statuses
        val refresh = state.presentationStatusRefresh
        val isPayment = preview.transactionData.any { it.isPaymentTransaction }
        val submission = rememberSharingSubmission(
            reviewKey = listOf(preview, state.claimReview, state.presentationNavigationResetKey,
                state.selectedPresentationCredentialOptions, state.selectedPresentationDisclosureOptions),
            credentialStatuses = selectedReviewStatuses(information,
                state.selectedPresentationCredentialOptions, reviewedStatuses ?: state.credentialStatuses),
            paymentReview = state.paymentReview, isPayment = isPayment,
            paymentTransactions = (state.claimReview as? WalletDemoClaimReview.Ready)?.review?.transactions ?: preview.transactionData,
            enabled = state.presentationReviewEnabled && refresh == null,
            selectionComplete = information != null && state.claimReview.canConfirm && state.presentationCredentialSelectionComplete(),
            onSubmit = { revisions -> state.presentationSubmission(revisions)?.let(onSubmit) },
        )
        val refreshActions = statuses.reviewRefresh
        val navigationKey = state.presentationNavigationResetKey
        DisposableEffect(preview.previewHandle, navigationKey, statuses.contextKey) {
            onDispose { refreshActions?.release?.invoke(preview.previewHandle, navigationKey) }
        }
        CompositionLocalProvider(LocalCredentialStatusUi provides statuses.copy(
            check = refreshActions?.let { actions -> { id ->
                if (submission.canRefresh() && state.presentationReviewEnabled)
                    actions.check(id, preview.previewHandle, navigationKey)
            } },
            checking = statuses.checking || refresh != null || !submission.refreshAllowed || !state.presentationReviewEnabled,
            snapshot = statuses.snapshot.copy(
                credentials = statuses.snapshot.credentials + reviewedStatuses?.credentials.orEmpty(),
                refreshing = statuses.snapshot.refreshing +
                    listOfNotNull(refresh?.takeIf { it.phase == WalletDemoReviewStatusRefresh.Phase.Checking }?.credentialId),
            ),
        )) {
        ReviewScaffold(
            fillViewport = fillViewport,
            modifier = modifier.testTag(WalletUiTestTags.PresentTabContent),
            actions = {
                SharingActionsRow(
                    submission = submission,
                    paymentReview = state.paymentReview,
                    isPayment = isPayment,
                    enabled = state.presentationReviewEnabled,
                    onCancel = onCancel,
                    onReject = onReject,
                    showCancelWithReject = false,
                )
            },
        ) {
            feedback?.invoke()
            RequestHistoryButton(preview.previewHandle.historyEntryId)
            ReviewChangedNotice(submission)
            state.credentialStatusError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            SharingReviewSection(
                paymentReview = state.paymentReview,
                claimReview = state.claimReview,
                onRetryClaimReview = onRetryClaimReview,
                review = preview.toSharingReview(),
                information = information,
                selectedCredentialOptions = state.selectedPresentationCredentialOptions,
                selectedDisclosureOptions = state.selectedPresentationDisclosureOptions,
                enabled = state.presentationReviewEnabled,
                readOnly = false,
                onToggleCredential = onToggleCredential,
                onToggleDisclosures = onToggleDisclosures,
                compact = false,
            )
        }
        SideEffect {
            if (refresh?.phase == WalletDemoReviewStatusRefresh.Phase.AwaitingRender) refreshActions?.rendered?.invoke(refresh.id)
        }
        }
        return
    }

    if (error != null) ReviewScaffold(modifier, fillViewport) {
        RequestHistoryButton(error.previewHandle.historyEntryId)
        PresentationErrorSection(error, enabled = state.presentationReviewEnabled,
            onNotifyVerifier = onReject, onDismiss = onCancel)
    } else WalletRequestStatus(state, onRetry = onPreview,
        retryEnabled = state.presentationPreviewActionEnabled && state.requestDrafts.presentationRequestUrl.isNotBlank(),
        modifier = modifier.testTag(WalletUiTestTags.PresentTabContent), fillViewport = fillViewport)
}

@Composable
private fun RequestHistoryButton(id: String?) {
    val destination = LocalWalletRequestHistory.current
    if (id == null || destination == null) return
    val open = androidx.compose.runtime.saveable.rememberSaveable(id) { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.material3.TextButton({ open.value = true }) { Text("Report this request") }
    if (open.value) destination(id) { open.value = false }
}
