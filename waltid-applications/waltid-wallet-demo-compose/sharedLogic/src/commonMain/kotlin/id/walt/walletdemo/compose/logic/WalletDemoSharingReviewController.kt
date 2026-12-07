package id.walt.walletdemo.compose.logic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Annex C takes a selection. OpenID4VP takes the exact review that produced the displayed values. */
sealed interface WalletDemoSharingSubmission

class WalletDemoProviderReview(
    val claims: WalletDemoPreparedClaimReview,
    val statuses: WalletDemoCredentialStatuses,
    val payment: WalletDemoPaymentConsent?,
    val requiresAppReview: Boolean,
    val submit: suspend () -> Unit,
) : WalletDemoSharingSubmission

/** Request-owned selection and consent. Hosts may be recreated without preparing another request. */
class WalletDemoSharingReviewController(
    val review: WalletDemoSharingReview,
    private val scope: CoroutineScope,
    private val project: (suspend (WalletDemoSharingSelection) -> WalletDemoProviderReview)? = null,
    private val prepare: (suspend (WalletDemoSharingSelection) -> WalletDemoPaymentConsent?)? = null,
) {
    data class State(
        val selection: WalletDemoSharingSelection,
        val payment: WalletDemoPaymentReview,
        val information: WalletDemoClaimReview = WalletDemoClaimReview.Legacy,
        val prepared: WalletDemoProviderReview? = null,
    )

    private val reviewingPayment = prepare != null || (project != null && review.request.transactionData.any { it.isPaymentTransaction })
    private val mutableState = MutableStateFlow(loading(WalletDemoSharingSelection(credentials = review.defaultCredentialSelection())))
    val state = mutableState.asStateFlow()
    private var preparation: Job? = null
    private var generation = 0
    private var closed = false

    init {
        require(project == null || prepare == null) { "A provider review already includes any payment consent" }
        refreshConsent()
    }

    fun toggleCredential(selection: WalletDemoPresentationCredentialSelection) {
        if (closed) return
        val option = review.credentialOptions.firstOrNull { it.selection == selection } ?: return
        updateSelection(state.value.selection.toggleCredential(selection, option))
    }

    fun toggleDisclosure(selection: WalletDemoPresentationDisclosureSelection) {
        if (closed) return
        val option = review.credentialOptions.firstOrNull {
            it.queryId == selection.queryId && it.credentialId == selection.credentialId
        } ?: return
        if (option.selection !in state.value.selection.credentials) return
        if (option.disclosures.none { it.path == selection.path && it.selectable }) return
        updateSelection(state.value.selection.toggleDisclosure(selection))
    }

    /** Only the initial platform decision can skip the sheet. A failure or incomplete choice needs the UI. */
    suspend fun pickerSubmission(): WalletDemoProviderReview? {
        val initial = state.first {
            it.information !is WalletDemoClaimReview.Loading || !review.hasCompleteCredentialSelection(it.selection.credentials)
        }
        return (submissionFor(initial) as? WalletDemoProviderReview)?.takeUnless { it.requiresAppReview }
    }

    /** A stale click must never approve a newer review, even when the selection stayed the same. */
    fun submissionFor(rendered: State, revisions: Map<String, String> = emptyMap()): WalletDemoSharingSubmission? {
        if (closed || state.value !== rendered || !review.hasCompleteCredentialSelection(rendered.selection.credentials) ||
            !rendered.payment.canConfirm || !rendered.information.canConfirm) return null
        if (project != null) return rendered.prepared
        return rendered.selection.copy(paymentConsentRevision = rendered.payment.consent?.revision, credentialStatusRevisions = revisions)
    }

    fun refreshChangedStatuses(snapshot: WalletDemoCredentialStatuses): Boolean {
        val reviewed = state.value.prepared?.statuses ?: return false
        val changed = reviewed.credentials.any { (id, status) ->
            val latest = snapshot.credentials[id]
            latest?.storeIndex != status.storeIndex || latest?.advisoryRevision != status.advisoryRevision
        }
        if (!changed) return false
        retry()
        return true
    }

    fun retry() {
        if (closed) return
        mutableState.value = loading(state.value.selection, state.value.information.previousReady)
        refreshConsent()
    }

    fun close() {
        closed = true
        generation++
        preparation?.cancel()
    }

    private fun updateSelection(selection: WalletDemoSharingSelection) {
        if (selection == state.value.selection) return
        mutableState.value = loading(selection, state.value.information.previousReady)
        refreshConsent()
    }

    private fun loading(selection: WalletDemoSharingSelection, previous: WalletDemoClaimReview.Ready? = null) = State(
        selection,
        if (reviewingPayment) WalletDemoPaymentReview.Loading else WalletDemoPaymentReview.NotRequired,
        if (project == null) WalletDemoClaimReview.Legacy else WalletDemoClaimReview.Loading(previous),
    )

    private fun refreshConsent() {
        val revision = ++generation
        preparation?.cancel()
        if (prepare == null && project == null) return
        val selection = state.value.selection
        if (!review.hasCompleteCredentialSelection(selection.credentials)) return
        preparation = scope.launch {
            val next = try {
                if (project == null) State(selection, prepare?.invoke(selection).toPaymentReview())
                else {
                    val prepared = project(selection)
                    val groups = withContext(Dispatchers.Default) {
                        prepared.claims.toEffectiveSharingInformation(review.credentialOptions, selection.disclosures)
                    }
                    State(selection, prepared.payment.toPaymentReview(), WalletDemoClaimReview.Ready(prepared.claims, groups), prepared)
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                if (project == null) State(selection, WalletDemoPaymentReview.Blocked(cause.message ?: "Payment instructions are unavailable."))
                else State(
                    selection,
                    if (reviewingPayment) WalletDemoPaymentReview.Blocked("Payment details are unavailable.") else WalletDemoPaymentReview.NotRequired,
                    WalletDemoClaimReview.Failed(cause.message ?: "Couldn't update the information to share."),
                )
            }
            currentCoroutineContext().ensureActive()
            if (!closed && generation == revision) mutableState.value = next
        }
    }

    private fun WalletDemoPaymentConsent?.toPaymentReview() =
        this?.let { WalletDemoPaymentReview.Ready(it) } ?: WalletDemoPaymentReview.NotRequired
}
