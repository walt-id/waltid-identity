package id.walt.walletdemo.compose.android

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.credentials.ExperimentalDigitalCredentialApi
import id.walt.wallet2.mobile.WalletFailure
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialCreateProvider
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialCreateResponse
import id.walt.wallet2.mobile.issuance.IssuanceAuthorizationId
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.WalletDemoOfferCreateUiState
import id.walt.walletdemo.compose.ui.WalletDemoOfferDraft
import id.walt.walletdemo.compose.ui.prefetchOfferCardArt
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
    private var protocol: String? = null
    private var completion: Intent? = null
    // Cancellation must not discard SDK recovery handles after a remote operation has begun.
    private var preserveContinuations = false
    val draft = WalletDemoOfferDraft()
    var state by mutableStateOf<WalletDemoOfferCreateUiState>(WalletDemoOfferCreateUiState.Loading)
        private set

    override suspend fun prepare(intent: Intent) {
        val prepared = client.prepare(intent)
        protocol = prepared.protocol
        holder = prepared.holder
        val started = prepared.session
        session = started
        currentCoroutineContext().ensureActive()
        if (result != null || released) return
        prefetchOfferCardArt(context, started.preview)
        currentCoroutineContext().ensureActive()
        if (result == null && !released) state = WalletDemoOfferCreateUiState.Review(started.preview)
    }

    fun accept(txCode: String?, copies: Map<String, Int>) {
        val review = state as? WalletDemoOfferCreateUiState.Review ?: return
        val started = session ?: return
        if (review.submitting || result != null) return
        state = review.copy(submitting = true, errorMessage = null)
        perform {
            val selections = started.preview.credentialSelections(copies, requireNotNull(holder))
            when (started.grant) {
                WalletDemoIssuanceGrant.PreAuthorizedCode -> {
                    preserveContinuations = true
                    completeOutcome(client.accept(started.id, txCode, selections))
                }
                WalletDemoIssuanceGrant.AuthorizationCode -> {
                    val authorization = client.authorize(started.id, selections)
                    currentCoroutineContext().ensureActive()
                    pendingAuthorizationId = authorization.id
                    DigitalCredentialCreateAuthHandoff.register(context, authorization.id.value, authorization.request.state, authorization.request.redirectUri) { uri ->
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
            try { completeOutcome(client.completeAuthorization(id, callback)) }
            finally { clearAuthorization() }
        }
    }

    fun cancel() {
        if (busy()) return
        if (state is WalletDemoOfferCreateUiState.Receipt) { done(); return }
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
            val pending = client.continuations()
                .filter { it.id in previous.receipt.pendingIds }
            val saved = client.credentials().filter { it.id in previous.receivedIds }
            currentCoroutineContext().ensureActive()
            state = previous.copy(saved = saved, pending = pending, refreshError = null)
        }
    }

    private fun receiptOperation(previous: WalletDemoOfferCreateUiState.Receipt, action: suspend () -> Unit) {
        state = previous.copy(busy = true, refreshError = null)
        perform {
            try { action() }
            catch (cause: CancellationException) { throw cause }
            catch (cause: Exception) { state = previous.copy(refreshError = WalletFailure.classify(cause).userMessage) }
        }
    }

    private suspend fun completeOutcome(
        mapped: WalletDemoIssuanceOutcome,
        previous: WalletDemoOfferCreateUiState.Receipt? = null,
        resumingId: String? = null,
    ) {
        // Store changes are observable even when a later target fails.
        WalletDemoCredentialStoreNotifier.notifyChanged()
        var refreshError: String? = null
        val latest = try { client.continuations() }
        catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) {
            refreshError = "Could not refresh pending credentials. Check the wallet before starting another request."
            emptyList()
        }
        val outcome = mapped.withContinuations(latest, resumingId)
        if (previous == null && session?.grant == WalletDemoIssuanceGrant.PreAuthorizedCode &&
            outcome is WalletDemoIssuanceOutcome.Failed && !outcome.offerConsumed &&
            outcome.storedCredentialIds.isEmpty() && outcome.deferredCredentials.isEmpty()) {
            preserveContinuations = false
            state = WalletDemoOfferCreateUiState.Review(requireNotNull(session).preview, errorMessage = outcome.message)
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
        val ids = previous?.receivedIds.orEmpty() + newIds
        val pending = previous?.pending.orEmpty().filterNot { it.id == resumingId } + newPending
        val saved = try { client.credentials().filter { it.id in ids } }
        catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) {
            // The confirmed IDs keep missing details visible and recoverable in the receipt.
            previous?.saved.orEmpty()
        }
        currentCoroutineContext().ensureActive()
        if (completion == null) completion = Intent().also { data ->
            if (outcome is WalletDemoIssuanceOutcome.Failed) AndroidDigitalCredentialCreateProvider.setFailure(data)
            else AndroidDigitalCredentialCreateProvider.setResponse(data, AndroidDigitalCredentialCreateResponse.acknowledgment(
                protocol ?: AndroidDigitalCredentialCreateResponse.acknowledgment().protocol,
            ))
        }
        state = WalletDemoOfferCreateUiState.Receipt(
            receipt = WalletDemoIssuanceReceipt(session?.preview?.issuer, pending.map { it.id }.toSet(), previous?.receipt?.problem ?: problem),
            saved = saved, pending = pending.distinctBy { it.id }, receivedIds = ids,
            refreshError = refreshError,
        )
    }

    private fun busy(): Boolean = when (val current = state) {
        is WalletDemoOfferCreateUiState.Review -> current.submitting
        is WalletDemoOfferCreateUiState.WaitingForAuthorization -> current.completing
        is WalletDemoOfferCreateUiState.Receipt -> current.busy
        else -> false
    }

    override fun showFailure(cause: Exception) {
        val failure = WalletFailure.classify(cause)
        Log.e("WaltDigitalCredentials", "Digital credential issuance failed (${failure.name})")
        clearAuthorization()
        state = WalletDemoOfferCreateUiState.Failure(failure.userMessage)
    }

    override suspend fun releaseRequest() {
        try {
            clearAuthorization()
            session?.id?.let { id ->
                // Leave both completed and interrupted remote work for the SDK continuation path.
                if (!preserveContinuations) runCatching { client.cancel(id) }
            }
        } finally {
            client.close()
        }
    }

    private fun clearAuthorization() {
        pendingAuthorizationId?.let { DigitalCredentialCreateAuthHandoff.clear(context, it.value) }
        pendingAuthorizationId = null
    }
}
