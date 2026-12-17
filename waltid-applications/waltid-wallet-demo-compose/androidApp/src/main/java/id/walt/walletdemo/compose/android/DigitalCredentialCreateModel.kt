package id.walt.walletdemo.compose.android

import id.walt.wallet2.mobile.WalletFailure
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.credentials.ExperimentalDigitalCredentialApi
import id.walt.wallet2.mobile.issuance.IssuanceAuthorizationId
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialCreateProvider
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.WalletDemoOfferCreateUiState
import id.walt.walletdemo.compose.ui.WalletDemoOfferDraft
import id.walt.walletdemo.compose.ui.prefetchOfferCardArt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One issuance session, including its browser handoff and receipt, survives host recreation. */
@OptIn(ExperimentalDigitalCredentialApi::class)
internal class DigitalCredentialCreateModel(
    context: Context,
    client: DigitalCredentialCreateClient? = null,
) : DigitalCredentialActivityModel() {
    private val context = context.applicationContext
    private val client = client ?: WalletDigitalCredentialCreateClient(context, ::interactionActivity)
    private var session: WalletDemoIssuanceSession? = null
    private var pendingAuthorizationId: IssuanceAuthorizationId? = null
    private var holder: WalletDemoHolderBinding? = null
    private var offer: DigitalCredentialCreateClient.Offer? = null
    private var completion: Intent? = null
    // Cancellation must not discard SDK recovery handles after a remote operation has begun.
    private var preserveContinuations = false
    val draft = WalletDemoOfferDraft()
    var state by mutableStateOf<WalletDemoOfferCreateUiState>(WalletDemoOfferCreateUiState.Loading)
        private set

    override suspend fun prepare() {
        val prepared = client.prepare()
        offer = prepared
        holder = prepared.holder
        val started = prepared.session
        session = started
        currentCoroutineContext().ensureActive()
        if (result != null || released) return
        prefetchOfferCardArt(context, started.preview)
        currentCoroutineContext().ensureActive()
        if (result == null && !released) state = WalletDemoOfferCreateUiState.Review(started.preview, requestingOrigin = prepared.origin)
    }

    fun accept(txCode: String?, copies: Map<String, Int>) {
        val review = state as? WalletDemoOfferCreateUiState.Review ?: return
        val started = session ?: return
        if (review.submitting || result != null) return
        state = review.copy(submitting = true, errorMessage = null)
        perform {
            if (review.preview.awaitingSigning) {
                preserveContinuations = true
                completeOutcome(client.approveSigning(started.id), signingReview = review.preview.signingReview)
                return@perform
            }
            val selections = started.preview.credentialSelections(copies, requireNotNull(holder))
            when (started.grant) {
                WalletDemoIssuanceGrant.PreAuthorizedCode -> {
                    preserveContinuations = true
                    completeOutcome(client.accept(started.id, txCode, selections))
                }
                WalletDemoIssuanceGrant.AuthorizationCode -> {
                    val authorization = try {
                        client.authorize(started.id, selections)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        val reviewState = readIssuanceReviewState { client.issuanceReviewState(started.id) }
                        currentCoroutineContext().ensureActive()
                        preserveContinuations = reviewState == null
                        if (reviewState == IssuanceReviewState.Unavailable) throw error
                        state = review.copy(
                            preview = review.preview.copy(selectionLocked = reviewState != IssuanceReviewState.Editable),
                            errorMessage = error.message,
                        )
                        return@perform
                    }
                    currentCoroutineContext().ensureActive()
                    pendingAuthorizationId = authorization.id
                    DigitalCredentialCreateAuthHandoff.register(context, authorization.id.value, authorization.request.state, authorization.request.redirectUri, demoWalletConfig().walletId) { uri ->
                        scope.launch { awaitCurrentOperation(); continueAuthorization(uri) }
                    }
                    state = WalletDemoOfferCreateUiState.WaitingForAuthorization()
                    DigitalCredentialCreateAuthHandoff.openExternalBrowser(context, authorization.request.url)
                }
            }
        }
    }

    private fun continueAuthorization(callback: String) {
        val waiting = state as? WalletDemoOfferCreateUiState.WaitingForAuthorization ?: return
        val id = pendingAuthorizationId ?: return
        if (waiting.completing || result != null || released) return
        state = waiting.copy(completing = true)
        // The callback trampoline can be in a different task from the Credential Manager caller.
        // Reorder the existing provider in its own task; do not clear it or replay its request.
        interactionActivity()?.let { activity ->
            activity.startActivity(Intent(activity, DigitalCredentialCreateActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }
        preserveContinuations = true
        perform {
            val outcome = client.completeAuthorization(id, callback)
            if (outcome.retainsBrowserAuthorization) {
                preserveContinuations = false
                state = waiting
                DigitalCredentialCreateAuthHandoff.release(id.value)
            } else {
                clearAuthorization()
                completeOutcome(outcome)
            }
        }
    }

    fun cancel() {
        if (busy()) return
        if (state is WalletDemoOfferCreateUiState.Receipt) { done(); return }
        val review = state as? WalletDemoOfferCreateUiState.Review
        if (review?.preview?.awaitingSigning == true) {
            val sessionId = session?.id ?: return
            state = review.copy(submitting = true, errorMessage = null)
            perform {
                val failure = try {
                    client.declineSigning(sessionId).signingDeclineError()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    error.issuanceMessage("Could not decline signing. Check the request in your wallet.")
                }
                currentCoroutineContext().ensureActive()
                if (failure == null) finish(Intent().also { AndroidDigitalCredentialCreateProvider.setCancellation(it) })
                else state = review.copy(errorMessage = failure)
            }
            return
        }
        val data = Intent()
        if (state is WalletDemoOfferCreateUiState.Failure) AndroidDigitalCredentialCreateProvider.setFailure(data)
        else AndroidDigitalCredentialCreateProvider.setCancellation(data)
        finish(data)
    }

    /** Back returns to the provider picker; explicit Cancel ends the caller's operation. */
    fun back() {
        if (busy()) return
        if (state is WalletDemoOfferCreateUiState.Receipt) done() else finish()
    }

    fun done() {
        if ((state as? WalletDemoOfferCreateUiState.Receipt)?.busy != false) return
        completion?.let(::finish)
    }

    fun resume(id: String) {
        val previous = state as? WalletDemoOfferCreateUiState.Receipt ?: return
        if (previous.busy || previous.pending.none { it.id == id && it.status.canResume }) return
        receiptOperation(previous) { completeOutcome(client.resume(id), previous, id) }
    }

    /** Refresh only reads retained state; it never repeats an issuance request. */
    fun refresh() {
        val previous = state as? WalletDemoOfferCreateUiState.Receipt ?: return
        if (previous.busy) return
        receiptOperation(previous) {
            val latest = client.continuations()
            val evidence = deliveryEvidence(previous.receipt.sessionId, previous.receipt.pendingIds, client::deliveryResults)
            val receipt = evidence.reconcile(previous.receipt)
            val pending = latest.filter { it.id in receipt.pendingIds && (it.sessionId == null || it.sessionId == receipt.sessionId) }
            val ids = previous.receivedIds + evidence.savedIds
            val saved = readSaved(ids, previous.saved)
            currentCoroutineContext().ensureActive()
            state = previous.copy(receipt = receipt, saved = saved, pending = pending, receivedIds = ids, refreshError = null)
        }
    }

    private fun receiptOperation(previous: WalletDemoOfferCreateUiState.Receipt, action: suspend () -> Unit) {
        state = previous.copy(busy = true, refreshError = null)
        perform {
            try { action() }
            catch (cause: CancellationException) { throw cause }
            catch (cause: Exception) { state = previous.copy(refreshError = cause.issuanceMessage()) }
        }
    }

    private suspend fun completeOutcome(
        mapped: WalletDemoIssuanceOutcome,
        previous: WalletDemoOfferCreateUiState.Receipt? = null,
        resumingId: String? = null,
        signingReview: WalletDemoIssuanceOutcome.Failed? = null,
    ) {
        // Store changes are observable even when a later target fails.
        WalletDemoCredentialStoreNotifier.notifyChanged()
        var refreshError: String? = null
        val latest = try { client.continuations() }
        catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) {
            val reason = cause.issuanceMessage("Could not refresh pending credentials.")
            refreshError = "$reason Check the wallet before starting another request."
            null
        }
        val expected = previous?.receipt?.pendingIds ?: signingReview?.deferredCredentials.orEmpty().map { it.id }.toSet()
        val evidence = deliveryEvidence(session?.id, expected, client::deliveryResults)
        val resuming = previous?.pending?.firstOrNull { it.id == resumingId }
        val outcome = mapped.withContinuations(latest, resuming, signingReview, evidence)
            .withRevocationMessage(session?.preview, draft.copies)
        if (previous == null && outcome is WalletDemoIssuanceOutcome.Failed && !outcome.offerConsumed &&
            (outcome.signing != null || (outcome.retry is WalletDemoIssuanceRetry.Offer &&
                outcome.storedCredentialIds.isEmpty() && outcome.deferredCredentials.isEmpty()))) {
            val review = outcome.signingReviewAfter(signingReview, evidence)
            preserveContinuations = review != null
            val started = requireNotNull(session)
            val stateAfterFailure = readIssuanceReviewState { client.issuanceReviewState(started.id) }
            currentCoroutineContext().ensureActive()
            val preview = started.preview.copy(signingReview = review, selectionLocked = stateAfterFailure != IssuanceReviewState.Editable)
            state = WalletDemoOfferCreateUiState.Review(
                preview, errorMessage = (review ?: outcome).messageWithProgress(), requestingOrigin = checkNotNull(offer).origin,
            )
            return
        }
        val newIds: List<String>
        val newPending: List<WalletDemoDeferredCredential>
        val problem: WalletDemoIssuanceProblem?
        when (outcome) {
            is WalletDemoIssuanceOutcome.Stored -> { newIds = outcome.credentialIds; newPending = emptyList(); problem = null }
            is WalletDemoIssuanceOutcome.Deferred -> { newIds = outcome.storedCredentialIds; newPending = outcome.credentials; problem = null }
            is WalletDemoIssuanceOutcome.Failed -> { newIds = outcome.storedCredentialIds; newPending = outcome.deferredCredentials; problem = outcome.problem() }
            WalletDemoIssuanceOutcome.Cancelled -> {
                if (previous == null) {
                    finish(Intent().also { AndroidDigitalCredentialCreateProvider.setCancellation(it) })
                    return
                }
                newIds = emptyList(); newPending = emptyList(); problem = null
            }
        }
        val ids = previous?.receivedIds.orEmpty() + newIds + evidence.savedIds
        val prior = previous?.receipt?.let(evidence::reconcile)
        val pendingIds = (prior?.pendingIds.orEmpty() - listOfNotNull(resumingId)) + newPending.map { it.id }
        val priorProblem = prior?.problem.takeUnless { resumingId != null && prior?.problemDeliveryId == resumingId }
        val pending = (previous?.pending.orEmpty().filter { it.id != resumingId && it.id in pendingIds } + newPending)
            .distinctBy { it.id }
        val saved = try { readSaved(ids, previous?.saved.orEmpty()) }
        catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) {
            // The confirmed IDs keep missing details visible and recoverable in the receipt.
            previous?.saved.orEmpty()
        }
        currentCoroutineContext().ensureActive()
        if (completion == null) completion = if (outcome is WalletDemoIssuanceOutcome.Failed) {
            Intent().also(AndroidDigitalCredentialCreateProvider::setFailure)
        } else {
            checkNotNull(offer).acknowledge()
        }
        state = WalletDemoOfferCreateUiState.Receipt(
            receipt = WalletDemoIssuanceReceipt(session?.preview?.issuer, pendingIds, priorProblem ?: problem,
                sessionId = session?.id, problemDeliveryId = if (priorProblem != null) prior?.problemDeliveryId else resumingId),
            saved = saved, pending = pending, receivedIds = ids,
            refreshError = refreshError,
        )
    }

    private suspend fun readSaved(ids: Set<String>, previous: List<WalletDemoCredential>): List<WalletDemoCredential> {
        var failure: Exception? = null
        var readAny = false
        val saved = ids.mapNotNull { id ->
            try {
                client.credential(id).also { readAny = true }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Exception) {
                failure = cause
                previous.find { it.id == id }
            }
        }
        if (!readAny) failure?.let { throw it }
        return saved
    }

    private fun busy(): Boolean = when (val current = state) {
        is WalletDemoOfferCreateUiState.Review -> current.submitting
        is WalletDemoOfferCreateUiState.WaitingForAuthorization -> current.completing
        is WalletDemoOfferCreateUiState.Receipt -> current.busy
        else -> false
    }

    private fun Exception.issuanceMessage(fallback: String = WalletFailure.classify(this).userMessage): String =
        if (this is WalletDemoProviderActionRequired) instruction else fallback

    override fun showFailure(cause: Exception) {
        val failure = WalletFailure.classify(cause)
        val category = if (cause is WalletDemoProviderActionRequired) "providerSetup" else failure.name
        Log.e("WaltDigitalCredentials", "Digital credential issuance failed ($category)")
        clearAuthorization()
        state = WalletDemoOfferCreateUiState.Failure(if (session == null) offerPreparationMessage(cause) else cause.issuanceMessage())
    }

    override suspend fun releaseRequest() {
        try {
            val waiting = pendingAuthorizationId
            if (waiting != null && result == null) {
                DigitalCredentialCreateAuthHandoff.detach(waiting.value)
                return
            }
            clearAuthorization()
            session?.id?.let { id ->
                // Leave both completed and interrupted remote work for the SDK continuation path.
                if (!preserveContinuations) runCatching { client.cancel(id) }
            }
        } finally {
            withContext(NonCancellable) { client.close() }
        }
    }

    private fun clearAuthorization() {
        pendingAuthorizationId?.let { DigitalCredentialCreateAuthHandoff.clear(context, it.value) }
        pendingAuthorizationId = null
    }
}
