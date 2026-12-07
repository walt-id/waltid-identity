package id.walt.walletdemo.compose.logic.presentation

import id.walt.walletdemo.compose.logic.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class WalletDemoPresentationController(
    private val wallet: DemoWallet,
    private val state: MutableStateFlow<WalletDemoUiState>,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val foregroundSession: StateFlow<Any?>,
    private val installCredentialStatuses: (WalletDemoCredentialStatuses) -> Unit,
    private val setOperationError: (String, Throwable, WalletDemoTab) -> Unit,
) {
    private var presentationJob: Job? = null
    private var reviewJob: Job? = null

    fun cancelWork() {
        reviewJob?.cancel()
        presentationJob?.cancel()
    }

    fun statusSnapshotChanged(snapshot: WalletDemoCredentialStatuses) {
        val current = state.value
        val retained = (current.claimReview as? WalletDemoClaimReview.Ready)?.review?.retained ?: return
        if (current.presentationReviewEnabled && current.selectedPresentationCredentialOptions.any { selection ->
                retained.statuses.credentials[selection.credentialId]?.advisoryRevision != snapshot.credentials[selection.credentialId]?.advisoryRevision
            }) {
            preparePresentationReview()
        }
    }

    fun previewPresentation() {
        val current = state.value
        current.session as? WalletSessionState.Ready ?: return
        val requestUrl = current.requestDrafts.presentationRequestUrl.trim()
        if (
            requestUrl.isBlank() ||
            current.presentationReview != null ||
            current.isBusy
        ) {
            return
        }
        val request = PresentationRequest(requestUrl, current.presentationNavigationResetKey)
        val resolving = current.copy(
            operation = WalletOperationState.ResolvingPresentation,
            selectedPresentationCredentialOptions = emptySet(),
            selectedPresentationDisclosureOptions = emptySet(),
        )
        if (!state.compareAndSet(current, resolving)) return

        presentationJob = scope.launch(dispatcher) {
            var preview: WalletDemoPresentationPreviewResult? = null
            try {
                val resolvedPreview = wallet.previewPresentation(requestUrl)
                preview = resolvedPreview
                installCredentialStatuses(wallet.credentialStatusSnapshot())
                currentCoroutineContext().ensureActive()
                val installed = updatePresentationIfCurrent(request, WalletOperationState.ResolvingPresentation) {
                    it.copy(
                        operation = WalletOperationState.Idle,
                        presentationReview = resolvedPreview,
                        claimReview = if (wallet.supportsClaimReview && resolvedPreview is WalletDemoPresentationPreviewResult.Ready) WalletDemoClaimReview.Loading() else WalletDemoClaimReview.Legacy,
                        paymentReview = if (resolvedPreview is WalletDemoPresentationPreviewResult.Ready && resolvedPreview.preview.requiresPaymentConsent) WalletDemoPaymentReview.Loading else WalletDemoPaymentReview.NotRequired,
                        selectedPresentationCredentialOptions = when (resolvedPreview) {
                            is WalletDemoPresentationPreviewResult.Ready ->
                                resolvedPreview.preview.defaultCredentialSelection()
                            is WalletDemoPresentationPreviewResult.Invalid -> emptySet()
                        },
                        selectedPresentationDisclosureOptions = emptySet(),
                    )
                }
                if (!installed) {
                    wallet.discardPresentationPreview(resolvedPreview.previewHandle())
                } else {
                    preparePresentationReview()
                }
                preview = null
            } catch (cancellation: CancellationException) {
                preview?.let { resolvedPreview ->
                    withContext(NonCancellable) {
                        runCatching { wallet.discardPresentationPreview(resolvedPreview.previewHandle()) }
                    }
                }
                throw cancellation
            } catch (error: Throwable) {
                preview?.let { resolvedPreview ->
                    withContext(NonCancellable) {
                        runCatching { wallet.discardPresentationPreview(resolvedPreview.previewHandle()) }
                    }
                }
                updatePresentationIfCurrent(request, WalletOperationState.ResolvingPresentation) {
                    it.withFailedOperation(
                        WalletDisplayText.failure(WalletDisplayText.PreviewFailed, error),
                        WalletDemoTab.Present,
                    )
                }
            }
        }
    }

    private inline fun updatePresentationIfCurrent(
        request: PresentationRequest,
        expectedOperation: WalletOperationState,
        transform: (WalletDemoUiState) -> WalletDemoUiState,
    ): Boolean {
        while (true) {
            val current = state.value
            if (
                current.presentationNavigationResetKey != request.navigationResetKey ||
                current.requestDrafts.presentationRequestUrl.trim() != request.requestUrl ||
                current.operation != expectedOperation
            ) {
                return false
            }
            if (state.compareAndSet(current, transform(current))) return true
        }
    }

    private data class PresentationRequest(
        val requestUrl: String,
        val navigationResetKey: Int,
    )

    fun togglePresentationCredential(selection: WalletDemoPresentationCredentialSelection) {
        updatePresentationSelection { review, current ->
            val option = review.credentialOptions.firstOrNull { it.selection == selection }
                ?: return@updatePresentationSelection current
            current.toggleCredential(selection, option)
        }
    }

    fun togglePresentationDisclosure(selection: WalletDemoPresentationDisclosureSelection) {
        updatePresentationSelection { review, current ->
            val option = review.credentialOptions.firstOrNull {
                it.queryId == selection.queryId && it.credentialId == selection.credentialId
            } ?: return@updatePresentationSelection current
            if (option.selection !in current.credentials || option.disclosures.none { it.path == selection.path && it.selectable }) current
            else current.toggleDisclosure(selection)
        }
    }

    private fun updatePresentationSelection(
        transform: (WalletDemoPresentationPreview, WalletDemoSharingSelection) -> WalletDemoSharingSelection,
    ) {
        while (true) {
            val previous = state.value
            if (!previous.presentationReviewEnabled) return
            val preview = previous.presentationPreview ?: return
            val current = WalletDemoSharingSelection(previous.selectedPresentationCredentialOptions, previous.selectedPresentationDisclosureOptions)
            val next = transform(preview, current)
            if (next == current) return
            if (state.compareAndSet(previous, previous.copy(
                selectedPresentationCredentialOptions = next.credentials,
                selectedPresentationDisclosureOptions = next.disclosures,
                claimReview = if (wallet.supportsClaimReview) WalletDemoClaimReview.Loading(previous.claimReview.previousReady) else WalletDemoClaimReview.Legacy,
                paymentReview = if (preview.requiresPaymentConsent) WalletDemoPaymentReview.Loading else WalletDemoPaymentReview.NotRequired,
            ))) break
        }
        preparePresentationReview()
    }

    fun retryPresentationClaimReview() {
        if (state.value.presentationReviewEnabled) preparePresentationReview()
    }

    private fun preparePresentationReview() {
        reviewJob?.cancel()
        val current = state.value
        val preview = current.presentationPreview ?: return
        if (!preview.requiresPaymentConsent && !wallet.supportsClaimReview) {
            state.update { it.copy(paymentReview = WalletDemoPaymentReview.NotRequired, claimReview = WalletDemoClaimReview.Legacy) }
            return
        }
        state.update { it.copy(
            paymentReview = if (preview.requiresPaymentConsent) WalletDemoPaymentReview.Loading else WalletDemoPaymentReview.NotRequired,
            claimReview = if (wallet.supportsClaimReview) WalletDemoClaimReview.Loading(it.claimReview.previousReady) else WalletDemoClaimReview.Legacy,
        ) }
        if (!current.presentationCredentialSelectionComplete()) return
        reviewJob = scope.launch(dispatcher) {
            val did = (current.session as? WalletSessionState.Ready)?.did
            // Claim review and payment preparation share the SDK preview lease; never race them.
            val information = try {
                if (!wallet.supportsClaimReview) WalletDemoClaimReview.Legacy else {
                    val prepared = wallet.reviewPresentation(preview.previewHandle, current.selectedPresentationCredentialOptions.toList(),
                        current.selectedPresentationDisclosureOptions.toList(), did)
                    val groups = withContext(Dispatchers.Default) {
                        prepared.toEffectiveSharingInformation(preview.credentialOptions, current.selectedPresentationDisclosureOptions)
                    }
                    WalletDemoClaimReview.Ready(prepared, groups)
                }
            } catch (cause: CancellationException) { throw cause
            } catch (cause: Exception) { WalletDemoClaimReview.Failed(cause.message ?: "Couldn't update the information to share.") }
            val review = try {
                val retained = (information as? WalletDemoClaimReview.Ready)?.review?.retained
                if (retained != null) retained.payment?.let { WalletDemoPaymentReview.Ready(it) } ?: WalletDemoPaymentReview.NotRequired
                else if (preview.requiresPaymentConsent && !information.canConfirm)
                    WalletDemoPaymentReview.Blocked("Payment details are unavailable.")
                else if (preview.requiresPaymentConsent)
                    wallet.preparePaymentConsent(preview.previewHandle, current.selectedPresentationCredentialOptions.toList(),
                        current.selectedPresentationDisclosureOptions.toList(), did)
                        ?.let { WalletDemoPaymentReview.Ready(it) } ?: WalletDemoPaymentReview.NotRequired
                else WalletDemoPaymentReview.NotRequired
            } catch (cause: CancellationException) { throw cause
            } catch (cause: Exception) { WalletDemoPaymentReview.Blocked(cause.message ?: "Payment instructions are unavailable.") }
            currentCoroutineContext().ensureActive()
            state.update { latest ->
                if (latest.presentationPreview?.previewHandle == preview.previewHandle &&
                    latest.selectedPresentationCredentialOptions == current.selectedPresentationCredentialOptions &&
                    latest.selectedPresentationDisclosureOptions == current.selectedPresentationDisclosureOptions)
                    latest.copy(paymentReview = review, claimReview = information) else latest
            }
        }
    }

    fun submitPresentation(submission: WalletDemoPresentationSubmission) {
        if (foregroundSession.value == null) return
        val current = state.value
        val ready = current.session as? WalletSessionState.Ready ?: return
        if (!current.presentationReviewEnabled || !current.paymentReview.canConfirm || !current.claimReview.canConfirm || current.presentationStatusRefresh != null) return
        val reviewed = submission.selection
        if (submission.retained !== (current.claimReview as? WalletDemoClaimReview.Ready)?.review?.retained) return
        if (submission.previewHandle != current.presentationPreview?.previewHandle || submission.walletKeyId != ready.keyId ||
            submission.walletContext != current.credentialStatusContext ||
            submission.statusReviewEpoch != current.credentialStatuses.reviewEpoch ||
            reviewed.credentials != current.selectedPresentationCredentialOptions ||
            reviewed.disclosures != current.selectedPresentationDisclosureOptions.forSelectedCredentials(current.selectedPresentationCredentialOptions) ||
            reviewed.paymentConsentRevision != current.paymentReview.consent?.revision) {
            state.update { it.copy(credentialStatusError = "The review changed. Check the updated information before continuing.") }
            return
        }
        val requestUrl = current.requestDrafts.presentationRequestUrl.trim()
        val previewHandle = current.presentationPreview?.previewHandle ?: return
        val selectedCredentialOptions = current.selectedPresentationCredentialOptions.toList()
        val selectedDisclosureOptions = current.selectedPresentationDisclosureOptions
            .forSelectedCredentials(current.selectedPresentationCredentialOptions)
            .toList()
        if (requestUrl.isBlank()) return
        if (!current.presentationCredentialSelectionComplete()) {
            state.compareAndSet(
                current,
                current.withFailedOperation(
                    WalletDisplayText.failure(
                        WalletDisplayText.PresentFailed,
                        WalletDisplayText.SelectCredentialForEveryRequest,
                    ),
                    WalletDemoTab.Present,
                ),
            )
            return
        }
        val request = PresentationRequest(requestUrl, current.presentationNavigationResetKey)
        if (!state.compareAndSet(current, current.copy(operation = WalletOperationState.Presenting))) return

        presentationJob = scope.launch(dispatcher) {
            try {
                val retained = (current.claimReview as? WalletDemoClaimReview.Ready)?.review?.retained
                val result = retained?.submit?.invoke() ?: wallet.submitStatusReviewedPresentation(
                    previewHandle,
                    selectedCredentialOptions,
                    selectedDisclosureOptions,
                    did = ready.did,
                    paymentConsentRevision = current.paymentReview.consent?.revision,
                    reviewedStatus = reviewed.credentialStatusRevisions,
                    statusReviewEpoch = submission.statusReviewEpoch,
                )
                currentCoroutineContext().ensureActive()
                updatePresentationIfCurrent(request, WalletOperationState.Presenting) {
                    it.withPresentationResult(
                        result = result,
                        clearPreview = true,
                        clearSelections = true,
                    )
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                if (error is WalletDemoPresentationReviewChanged) {
                    var unavailable = false
                    try {
                        if (error is WalletDemoStatusReviewChanged) {
                            val snapshot = wallet.credentialStatusSnapshot()
                            currentCoroutineContext().ensureActive()
                            if (state.value.credentialStatusContext != submission.walletContext) return@launch
                            installCredentialStatuses(snapshot)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { unavailable = true }
                    currentCoroutineContext().ensureActive()
                    val invalidated = updatePresentationIfCurrent(request, WalletOperationState.Presenting) {
                        it.copy(operation = WalletOperationState.Idle, claimReview = WalletDemoClaimReview.Loading(), credentialStatusError = if (unavailable)
                            "Status changed, but its latest details are unavailable. Try again." else error.message,
                            credentialStatuses = if (unavailable) it.credentialStatuses.copy(readState = WalletDemoStatusReadState.Unavailable) else it.credentialStatuses)
                    }
                    if (invalidated) preparePresentationReview()
                    return@launch
                }
                updatePresentationIfCurrent(request, WalletOperationState.Presenting) {
                    it.withFailedOperation(
                        WalletDisplayText.failure(WalletDisplayText.PresentFailed, error),
                        WalletDemoTab.Present,
                    ).copy(
                        presentationReview = null,
                        paymentReview = WalletDemoPaymentReview.NotRequired,
                        claimReview = WalletDemoClaimReview.Legacy,
                        requestDrafts = it.requestDrafts.copy(presentationRequestUrl = ""),
                        selectedPresentationCredentialOptions = emptySet(),
                        selectedPresentationDisclosureOptions = emptySet(),
                        presentationCompleted = true,
                    )
                }
            }
        }
    }

    private fun WalletDemoUiState.withPresentationResult(
        result: WalletDemoOperationResult,
        clearPreview: Boolean = false,
        clearSelections: Boolean = false,
        resetNavigation: Boolean = false,
    ): WalletDemoUiState {
        val success = result as? WalletDemoOperationResult.Success
        val pending = success?.continuation?.let { continuation ->
            WalletDemoPendingPresentationContinuation(
                continuation = continuation,
                successMessage = success.message,
            )
        }

        return copy(
            statusOccurrenceId = statusOccurrenceId + 1,
            operation = when {
                result is WalletDemoOperationResult.Failure -> WalletOperationState.Failed(
                    message = result.message,
                    tab = WalletDemoTab.Present,
                )
                pending != null -> operation
                else -> WalletOperationState.Succeeded(
                    message = success!!.message,
                    tab = WalletDemoTab.Present,
                )
            },
            presentationReview = if (clearPreview) null else presentationReview,
            claimReview = if (clearPreview) WalletDemoClaimReview.Legacy else claimReview,
            requestDrafts = if (clearPreview) {
                requestDrafts.copy(presentationRequestUrl = "")
            } else {
                requestDrafts
            },
            selectedPresentationCredentialOptions =
                if (clearSelections) emptySet() else selectedPresentationCredentialOptions,
            selectedPresentationDisclosureOptions =
                if (clearSelections) emptySet() else selectedPresentationDisclosureOptions,
            presentationCompleted = pending == null,
            pendingPresentationContinuation = pending,
            presentationNavigationResetKey =
                if (resetNavigation || clearPreview) presentationNavigationResetKey + 1 else presentationNavigationResetKey,
        )
    }

    fun cancelPresentationReview() {
        val current = state.value
        if (!current.presentationReviewEnabled) return
        val previewHandle = current.activePresentationPreviewHandle() ?: return
        if (!state.compareAndSet(
                current,
                current.withPublishedStatus().copy(
                    operation = WalletOperationState.Succeeded(
                        message = WalletDisplayText.PresentationReviewCancelled,
                        tab = WalletDemoTab.Present,
                    ),
                    presentationReview = null,
                    paymentReview = WalletDemoPaymentReview.NotRequired,
                    claimReview = WalletDemoClaimReview.Legacy,
                    requestDrafts = current.requestDrafts.copy(presentationRequestUrl = ""),
                    selectedPresentationCredentialOptions = emptySet(),
                    selectedPresentationDisclosureOptions = emptySet(),
                    presentationCompleted = false,
                    presentationNavigationResetKey = current.presentationNavigationResetKey + 1,
                ),
            )
        ) return
        cancelWork()
        scope.launch(dispatcher) {
            runCatching { wallet.discardPresentationPreview(previewHandle) }
                .onFailure { error -> setOperationError(WalletDisplayText.PresentFailed, error, WalletDemoTab.Present) }
        }
    }

    fun rejectPresentation() {
        val current = state.value
        current.session as? WalletSessionState.Ready ?: return
        if (!current.presentationReviewEnabled) return
        val previewHandle = current.activePresentationPreviewHandle() ?: return
        val isReportingError = current.presentationReview is WalletDemoPresentationPreviewResult.Invalid
        val request = PresentationRequest(
            current.requestDrafts.presentationRequestUrl.trim(),
            current.presentationNavigationResetKey,
        )
        if (!state.compareAndSet(current, current.copy(operation = WalletOperationState.DecliningPresentation))) return

        presentationJob = scope.launch(dispatcher) {
            try {
                val result = wallet.rejectPresentation(previewHandle)
                currentCoroutineContext().ensureActive()
                updatePresentationIfCurrent(request, WalletOperationState.DecliningPresentation) {
                    it.withPresentationResult(
                        result = if (isReportingError && result is WalletDemoOperationResult.Success) {
                            result.copy(message = WalletDisplayText.VerifierNotified)
                        } else {
                            result
                        },
                        clearPreview = true,
                        clearSelections = true,
                        resetNavigation = true,
                    )
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                updatePresentationIfCurrent(request, WalletOperationState.DecliningPresentation) {
                    it.withFailedOperation(
                        WalletDisplayText.failure(WalletDisplayText.RejectFailed, error),
                        WalletDemoTab.Present,
                    ).copy(
                        presentationReview = null,
                        paymentReview = WalletDemoPaymentReview.NotRequired,
                        claimReview = WalletDemoClaimReview.Legacy,
                        requestDrafts = it.requestDrafts.copy(presentationRequestUrl = ""),
                        selectedPresentationCredentialOptions = emptySet(),
                        selectedPresentationDisclosureOptions = emptySet(),
                        presentationCompleted = true,
                        presentationNavigationResetKey = it.presentationNavigationResetKey + 1,
                    )
                }
            }
        }
    }

}
