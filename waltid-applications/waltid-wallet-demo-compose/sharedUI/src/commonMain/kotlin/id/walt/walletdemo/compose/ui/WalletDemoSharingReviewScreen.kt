package id.walt.walletdemo.compose.ui

import id.walt.walletdemo.compose.ui.components.WalletHeaderButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import id.walt.walletdemo.compose.logic.WalletDemoClaimReview
import id.walt.walletdemo.compose.logic.WalletDemoPaymentConsent
import id.walt.walletdemo.compose.logic.WalletDemoPresentationCredentialSelection
import id.walt.walletdemo.compose.logic.WalletDemoSharingReview
import id.walt.walletdemo.compose.logic.WalletDemoSharingSelection
import id.walt.walletdemo.compose.logic.WalletDemoSharingSubmission
import id.walt.walletdemo.compose.logic.WalletDemoSharingReviewController
import id.walt.walletdemo.compose.logic.canConfirm
import id.walt.walletdemo.compose.logic.hasCompleteCredentialSelection
import id.walt.walletdemo.compose.logic.isPaymentTransaction
import id.walt.walletdemo.compose.ui.components.ReviewScaffold
import id.walt.walletdemo.compose.ui.components.SharingActionsRow
import id.walt.walletdemo.compose.ui.components.ReviewChangedNotice
import id.walt.walletdemo.compose.ui.components.rememberSharingSubmission
import id.walt.walletdemo.compose.ui.components.LocalCredentialStatusUi
import id.walt.walletdemo.compose.ui.components.SharingReviewSection
import id.walt.walletdemo.compose.ui.components.selectedReviewStatuses
import id.walt.walletdemo.compose.ui.components.rememberSharingInformation
import id.walt.walletdemo.compose.ui.components.WalletScreenHeader
import id.walt.walletdemo.compose.ui.components.WalletIcon
import id.walt.walletdemo.compose.ui.components.WalletSymbol
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import id.walt.walletdemo.compose.logic.WalletDemoCredentialStatuses
import id.walt.walletdemo.compose.ui.components.CredentialStatusUiContext

/**
 * Shared modal review for provider hosts. Choices and payment consent belong to the request owner.
 * The caller owns transport and OS results: [onCancel] declines, while [onBackAtRoot] can return
 * to Credential Manager's selector without answering. Busy reviews block dismissal; a null
 * [onBackAtRoot] makes the sheet non-dismissible. [compact] shortens the selection heading.
 */
@Composable
fun WalletDemoSharingReviewScreen(
    review: WalletDemoSharingReview,
    title: String,
    onSubmit: (WalletDemoSharingSubmission) -> Unit,
    onCancel: () -> Unit,
    onReject: (() -> Unit)? = null,
    enabled: Boolean = true,
    onBackAtRoot: (() -> Unit)? = null,
    compact: Boolean = true,
    preparePaymentConsent: (suspend (WalletDemoSharingSelection) -> WalletDemoPaymentConsent?)? = null,
    controller: WalletDemoSharingReviewController? = null,
    credentialStatuses: WalletDemoCredentialStatuses? = null,
    statusReviewNotice: String? = null,
) {
    val scope = rememberCoroutineScope()
    val owner = controller ?: remember(review) { WalletDemoSharingReviewController(review, scope, prepare = preparePaymentConsent) }
    require(owner.review == review) { "The review controller belongs to another request" }
    DisposableEffect(owner) { onDispose { if (controller == null) owner.close() } }
    // Capture the frame that displayed the decision, even if a warning dialog delays the click.
    val state = owner.state.collectAsState().value
    val selection = state.selection
    val paymentReview = state.payment
    val live = credentialStatuses ?: LocalCredentialStatusUi.current.snapshot
    val reviewed = state.prepared?.statuses
    // Use the reviewed advisory on selected cards. A failed live status read still blocks approval.
    val statuses = if (reviewed == null) live else live.copy(
        credentials = live.credentials + reviewed.credentials,
        legacySubmission = false,
    )
    val submit: (Map<String, String>) -> Unit = { revisions ->
        owner.submissionFor(state, revisions)?.let(onSubmit)
    }
    val information by rememberSharingInformation(review.credentialOptions, state.information is WalletDemoClaimReview.Legacy)
    val selectionComplete = information != null && state.information.canConfirm && review.hasCompleteCredentialSelection(selection.credentials)

    CompositionLocalProvider(LocalCredentialStatusUi provides CredentialStatusUiContext(statuses,
        contextKey = LocalCredentialStatusUi.current.contextKey ?: owner)) {
    val submission = rememberSharingSubmission(
        reviewKey = listOf(owner, state),
        credentialStatuses = selectedReviewStatuses(information, selection.credentials, reviewed ?: statuses),
        paymentReview = paymentReview,
        paymentTransactions = (state.information as? WalletDemoClaimReview.Ready)?.review?.transactions ?: review.request.transactionData,
        isPayment = review.request.transactionData.any { it.isPaymentTransaction },
        enabled = enabled, selectionComplete = selectionComplete, onSubmit = submit,
    )
    WalletReviewHost(dismissEnabled = enabled, onDismiss = onBackAtRoot) {
        ReviewScaffold(
            fillViewport = false,
            header = {
                WalletScreenHeader(title) {
                    WalletHeaderButton(onClick = onBackAtRoot ?: onCancel, enabled = enabled,
                        modifier = Modifier.testTag(WalletUiTestTags.FlowBack)) {
                        WalletIcon(WalletSymbol.Decline, "Close request")
                    }
                }
            },
            actions = {
                SharingActionsRow(
                    submission = submission,
                    paymentReview = paymentReview,
                    isPayment = review.request.transactionData.any { it.isPaymentTransaction },
                    enabled = enabled,
                    onCancel = onCancel,
                    onReject = onReject,
                    showCancelWithReject = false,
                )
            },
        ) {
            statusReviewNotice?.let { Text(it) }
            ReviewChangedNotice(submission)
            SharingReviewSection(
                paymentReview = paymentReview,
                claimReview = state.information,
                onRetryClaimReview = owner::retry,
                review = review,
                information = information,
                selectedCredentialOptions = selection.credentials,
                selectedDisclosureOptions = selection.disclosures,
                enabled = enabled,
                compact = compact,
                onToggleCredential = owner::toggleCredential,
                onToggleDisclosures = owner::toggleDisclosures,
            )
        }
    }
    }
}

/** Compose test tags the sharing review exposes to platform UI automation. */
object WalletDemoSharingReviewTestTags {
    /** Root of the review surface. */
    val Review: String get() = WalletUiTestTags.PresentationReview

    /** Share confirmation button. */
    val ShareButton: String get() = WalletUiTestTags.PresentationSubmitButton

    /** Cancel button. */
    val CancelButton: String get() = WalletUiTestTags.PresentationCancelButton

    /** Selection row for the given presentation option. */
    fun credentialRow(queryId: String, credentialId: String): String =
        WalletUiTestTags.presentationCredential(
            WalletDemoPresentationCredentialSelection(queryId = queryId, credentialId = credentialId).id,
        )

    /** Requester section. */
    val RequesterSection: String get() = WalletUiTestTags.PresentationVerifierSection

    /** Reader-authentication section, rendered only for protocols that have reader auth. */
    val ReaderTrustSection: String get() = WalletUiTestTags.PresentationReaderTrustSection

    /** Response-protection section. */
    val ResponseProtectionSection: String get() = WalletUiTestTags.PresentationResponseProtectionSection
}
