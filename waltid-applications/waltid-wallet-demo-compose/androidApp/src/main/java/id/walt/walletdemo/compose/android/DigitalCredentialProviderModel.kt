package id.walt.walletdemo.compose.android

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.handlers.PresentationReviewChangedException
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialProvider
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialProviderInput
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialPreview
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialResponse
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.PresentationDisclosureSelection
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import id.walt.walletdemo.compose.logic.WalletDemoCredentialStatuses
import id.walt.walletdemo.compose.logic.WalletDemoProviderReview
import id.walt.walletdemo.compose.logic.WalletDemoSharingReviewController
import id.walt.walletdemo.compose.logic.WalletDemoSharingSelection
import id.walt.walletdemo.compose.logic.WalletDemoSharingSubmission
import id.walt.walletdemo.compose.logic.WalletDemoStatusReadState
import id.walt.walletdemo.compose.logic.createAndroidDemoSharingSettingsStore
import id.walt.walletdemo.compose.logic.openAndroidDemoWallet
import id.walt.walletdemo.compose.logic.toDemoClaimReview
import id.walt.walletdemo.compose.logic.toDemoStatuses
import id.walt.walletdemo.compose.logic.toSharingReview
import id.waltid.openid4vp.wallet.DcApiRequestObjectTypeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import kotlin.time.Duration.Companion.minutes

internal class DigitalCredentialProviderModel(context: Context) : DigitalCredentialActivityModel() {
    class RequestError(val origin: String, val notifyVerifier: (FragmentActivity) -> Unit)

    private var requestReplaced = false
    var requestError by mutableStateOf<RequestError?>(null)
        private set
    var credentialStatuses by mutableStateOf(WalletDemoCredentialStatuses(readState = WalletDemoStatusReadState.Loading))
        private set
    var statusReviewNotice by mutableStateOf<String?>(null)
        private set
    private var statusWallet: Wallet? = null
    private val context = context.applicationContext
    private var discardReview: (suspend () -> Unit)? = null
    private var submitAnnexSelection: (suspend (WalletDemoSharingSelection) -> Unit)? = null
    private var owner: WalletDemoSharingReviewController? = null
    var reviewController by mutableStateOf<WalletDemoSharingReviewController?>(null)
        private set
    var title by mutableStateOf("Share credentials")
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var submitting by mutableStateOf(false)
        private set

    override suspend fun prepare() {
        val allowlist = context.assets.open("privileged_apps.json").bufferedReader().use { it.readText() }
        val input = AndroidDigitalCredentialProvider.extract(requireNotNull(interactionActivity()), credentialBrokers, allowlist)
        discardReview = input::discard
        val config = demoWalletConfig()
        val created = openAndroidDemoWallet(context, config, ::interactionActivity)
        val wallet = created.wallet
        statusWallet = wallet
        created.bootstrap(config.selectedSigningProtection(context))
        val showPreview = createAndroidDemoSharingSettingsStore(context).showDcApiPresentationPreview()
        if (input.protocol == DigitalCredentialProtocols.ISO_MDOC_ANNEX_C) {
            val preview = input.previewAnnexC(wallet)
            currentCoroutineContext().ensureActive()
            if (result != null || released) return
            title = "Share mobile document?"
            val controller = WalletDemoSharingReviewController(preview.toSharingReview(), scope)
            owner = controller
            if (!showPreview) {
                val selection = controller.submissionFor(controller.state.value) as? WalletDemoSharingSelection
                    ?: error("The default selection cannot fulfill this request.")
                val submission = input.annexCSubmission(selection.toCredentialSelections())
                submitResponse { deliver(input, wallet.submitAnnexCPresentation(submission)) }
                return
            }
            submitAnnexSelection = { selection ->
                val submission = input.annexCSubmission(selection.toCredentialSelections())
                deliver(input, wallet.submitStatusReviewedAnnexCPresentation(submission, selection.credentialStatusRevisions))
            }
            showReview()
            return
        }

        val preview = previewOpenId4Vp(
            input.protocol,
            preview = { input.previewOpenId4Vp(wallet) },
            errorResponse = { input.errorResponse(wallet, it) },
        ) ?: return
        currentCoroutineContext().ensureActive()
        if (result != null || released) return
        title = "Share digital credential?"
        val controller = WalletDemoSharingReviewController(preview.toSharingReview(), scope, project = { selection ->
            val review = wallet.reviewDigitalCredentialPresentation(
                preview.requestId,
                PresentationSelection(
                    credentials = selection.toCredentialSelections(),
                    disclosures = selection.toDisclosureSelections(),
                ),
            )
            WalletDemoProviderReview(
                claims = review.claims.toDemoClaimReview(review.transactions),
                statuses = review.statuses.toDemoStatuses(),
            ) {
                deliver(input, wallet.submitDigitalCredentialPresentation(review))
            }
        })
        owner = controller
        if (showPreview) {
            showReview()
            return
        }
        val prepared = controller.defaultSubmission() ?: error("The default selection cannot fulfill this request.")
        currentCoroutineContext().ensureActive()
        if (result != null || released) return
        submitResponse(prepared.submit)
    }

    fun onRequestReplaced() {
        // The original input can still be waiting for wallet bootstrap or preview.
        requestReplaced = true
        if (requestError != null) finish()
    }

    suspend fun previewOpenId4Vp(
        protocol: String,
        preview: suspend () -> DigitalCredentialPreview,
        errorResponse: suspend (String) -> Intent,
    ): DigitalCredentialPreview? = try {
        preview()
    } catch (error: DcApiRequestObjectTypeException) {
        // Only the platform origin is authenticated. Never use claims from the failed request,
        // including its expiry, or infer permission from the normal sharing preview setting.
        if (error.protocol.value != protocol) throw error
        currentCoroutineContext().ensureActive()
        if (requestReplaced) finish()
        if (result == null && !released) {
            val approved = CompletableDeferred<WeakReference<FragmentActivity>>()
            // Match the wallet's preview lifetime, including time the device spends asleep.
            val lifetime = 10.minutes
            val deadline = SystemClock.elapsedRealtime() + lifetime.inWholeMilliseconds
            requestError = RequestError(error.origin) { approved.complete(WeakReference(it)) }
            try {
                val host = withTimeoutOrNull(lifetime) { approved.await() }?.get()
                if (host == null || host !== interactionActivity() || host.isFinishing || host.isDestroyed ||
                    SystemClock.elapsedRealtime() >= deadline) {
                    back()
                } else if (result == null && !released) {
                    submitResponse { deliver { errorResponse("invalid_request") } }
                }
            } finally {
                requestError = null
            }
        }
        null
    }

    private fun showReview() {
        if (reviewController != null) return
        val controller = checkNotNull(owner)
        val wallet = checkNotNull(statusWallet)
        reviewController = controller
        scope.launch {
            wallet.credentialStatuses.retryWhen { cause, _ ->
                if (cause is CancellationException) throw cause
                credentialStatuses = credentialStatuses.copy(readState = WalletDemoStatusReadState.Unavailable)
                statusReviewNotice = "Credential status is unavailable. Previous results are retained."
                delay(5_000)
                true
            }.collect {
                if (credentialStatuses.readState == WalletDemoStatusReadState.Unavailable) statusReviewNotice = null
                credentialStatuses = it.toDemoStatuses()
                if (!submitting && controller.refreshChangedStatuses(credentialStatuses)) {
                    statusReviewNotice = "Credential status changed. Review the updated information before sharing."
                }
            }
        }
    }

    fun submit(submission: WalletDemoSharingSubmission) {
        val controller = reviewController ?: return
        if (submitting || result != null || failure != null || released || !credentialStatuses.available) return
        val action = when (submission) {
            is WalletDemoProviderReview -> {
                if (controller.submissionFor(controller.state.value) !== submission) return
                submission.submit
            }
            is WalletDemoSharingSelection -> {
                val submit = submitAnnexSelection ?: return
                if (controller.submissionFor(controller.state.value, submission.credentialStatusRevisions) != submission) return
                suspend { submit(submission) }
            }
        }
        perform { submitResponse(action) }
    }

    private suspend fun submitResponse(action: suspend () -> Unit) {
        submitting = true
        statusReviewNotice = null
        try {
            action()
        } catch (cancelled: CancellationException) {
            // A dismissed signing prompt can cancel either submission while the activity is still open.
            currentCoroutineContext().ensureActive()
            finish()
            throw cancelled
        }
    }

    fun cancel() {
        if (submitting) return
        val resultIntent = Intent()
        if (failure == null) AndroidDigitalCredentialProvider.setCancellation(resultIntent)
        else AndroidDigitalCredentialProvider.setFailure(resultIntent)
        finish(resultIntent)
    }

    fun back() { if (!submitting) finish() }

    private suspend fun deliver(input: AndroidDigitalCredentialProviderInput, response: DigitalCredentialResponse) =
        deliver { input.response(response) }

    private suspend fun deliver(encode: suspend () -> Intent) {
        currentCoroutineContext().ensureActive()
        try {
            finish(encode())
        } catch (cause: Exception) {
            if (cause is CancellationException) throw cause
            // AndroidX can write a large response outside the intent. Never reuse the partial result.
            submitting = false
            failure = "Delivery is uncertain. Check with the requester before starting another request."
        }
    }

    override fun showFailure(cause: Exception) {
        Log.e("WaltDigitalCredentials", "Digital credential presentation failed (${cause::class.simpleName})")
        submitting = false
        if (submitAnnexSelection != null) {
            // Even a status change can follow a signature. Only a new request is safe to submit.
            failure = if (cause is CredentialStatusReviewChangedException) {
                "Credential status changed. Start a new request to review it before sharing."
            } else {
                "The document could not be shared. Start a new request."
            }
            return
        }
        if (reviewController != null && (cause is CredentialStatusReviewChangedException || cause is PresentationReviewChangedException)) {
            statusReviewNotice = cause.message
            owner?.retry()
            return
        }
        failure = cause.message ?: "The request could not be completed."
    }

    override suspend fun releaseRequest() {
        owner?.close()
        try {
            discardReview?.let { discard -> runCatching { discard() } }
        } finally {
            withContext(NonCancellable) { statusWallet?.close() }
        }
    }
}

private fun WalletDemoSharingSelection.toCredentialSelections(): List<PresentationCredentialSelection> =
    credentials.map { PresentationCredentialSelection(it.queryId, it.credentialId) }

private fun WalletDemoSharingSelection.toDisclosureSelections(): List<PresentationDisclosureSelection> =
    disclosures.map { PresentationDisclosureSelection(it.queryId, it.credentialId, it.path) }
