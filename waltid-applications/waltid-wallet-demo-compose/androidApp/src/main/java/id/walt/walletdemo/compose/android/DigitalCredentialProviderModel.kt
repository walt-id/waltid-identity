package id.walt.walletdemo.compose.android

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.credentials.provider.ProviderGetCredentialRequest
import id.walt.wallet2.handlers.PresentationReviewChangedException
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialProvider
import id.walt.wallet2.mobile.digitalcredentials.AnnexCPreview
import id.walt.wallet2.mobile.digitalcredentials.AnnexCRequest
import id.walt.wallet2.mobile.digitalcredentials.AnnexCSubmission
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
import id.walt.walletdemo.compose.logic.defaultCredentialSelection
import id.walt.walletdemo.compose.logic.openAndroidDemoWallet
import id.walt.walletdemo.compose.logic.toDemoClaimReview
import id.walt.walletdemo.compose.logic.toDemoPaymentConsent
import id.walt.walletdemo.compose.logic.toDemoStatuses
import id.walt.walletdemo.compose.logic.toSharingReview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class DigitalCredentialProviderModel(context: Context) : DigitalCredentialActivityModel() {
    var credentialStatuses by mutableStateOf(WalletDemoCredentialStatuses(readState = WalletDemoStatusReadState.Loading))
        private set
    var statusReviewNotice by mutableStateOf<String?>(null)
        private set
    private var statusWallet: Wallet? = null
    private val context = context.applicationContext
    private val resultIntent = Intent()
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

    override suspend fun prepare(intent: Intent) {
        val allowlist = context.assets.open("privileged_apps.json").bufferedReader().use { it.readText() }
        val input = AndroidDigitalCredentialProvider.extract(intent, allowlist)
        val config = demoWalletConfig()
        val created = openAndroidDemoWallet(context, config, ::interactionActivity)
        val wallet = created.wallet
        statusWallet = wallet
        created.bootstrap(config.selectedSigningProtection(context))
        val showPreview = createAndroidDemoSharingSettingsStore(context).showDcApiPresentationPreview()
        if (input.request.protocol == DigitalCredentialProtocols.ISO_MDOC_ANNEX_C) {
            val request = wallet.annexCRequest(input.request)
            val preview = wallet.previewAnnexCPresentation(request)
            currentCoroutineContext().ensureActive()
            if (result != null || released) return
            title = "Share mobile document?"
            val review = preview.toSharingReview()
            if (showPreview) {
                submitAnnexSelection = { selection -> submitAnnexC(wallet, preview, request, selection, input.providerRequest, true) }
                owner = WalletDemoSharingReviewController(review, scope)
                showReview()
            } else {
                submitting = true
                val selection = WalletDemoSharingSelection(credentials = review.defaultCredentialSelection())
                submitAnnexC(wallet, preview, request, selection, input.providerRequest, false)
            }
            return
        }

        val preview = wallet.previewDigitalCredentialPresentation(input.request)
        discardReview = { wallet.discardDigitalCredentialPreview(preview.requestId) }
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
                claims = review.claims.toDemoClaimReview(),
                statuses = review.statuses.toDemoStatuses(),
                payment = review.payment?.toDemoPaymentConsent(),
                requiresAppReview = review.requiresAppReview,
            ) {
                val response = wallet.submitDigitalCredentialPresentation(review)
                currentCoroutineContext().ensureActive()
                AndroidDigitalCredentialProvider.setResponse(resultIntent, response, input.providerRequest)
                finish(resultIntent)
            }
        })
        owner = controller
        val approved = if (showPreview) null else controller.pickerSubmission()
        currentCoroutineContext().ensureActive()
        if (result != null || released) return
        if (approved == null) showReview() else {
            submitting = true
            approved.submit()
        }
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
        if (submitting || result != null || released || !credentialStatuses.available) return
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
        submitting = true
        statusReviewNotice = null
        perform { action() }
    }

    fun cancel() {
        if (submitting) return
        if (failure == null) AndroidDigitalCredentialProvider.setCancellation(resultIntent)
        else AndroidDigitalCredentialProvider.setFailure(resultIntent)
        finish(resultIntent)
    }

    fun back() { if (!submitting) finish() }

    private suspend fun submitAnnexC(
        wallet: Wallet,
        preview: AnnexCPreview,
        request: AnnexCRequest,
        selection: WalletDemoSharingSelection,
        providerRequest: ProviderGetCredentialRequest,
        statusReviewEnabled: Boolean,
    ) {
        val submission = AnnexCSubmission(
            requestId = preview.requestId,
            verifiedOrigin = preview.verifiedOrigin,
            deviceRequestBase64Url = requireNotNull(request.rawRequest).deviceRequestBase64Url,
            encryptionInfoBase64Url = requireNotNull(request.rawRequest).encryptionInfoBase64Url,
            selectedCredentialOptions = selection.toCredentialSelections(),
        )
        val response = if (statusReviewEnabled) {
            wallet.submitStatusReviewedAnnexCPresentation(submission, selection.credentialStatusRevisions)
        } else wallet.submitAnnexCPresentation(submission)
        currentCoroutineContext().ensureActive()
        AndroidDigitalCredentialProvider.setResponse(resultIntent, response, providerRequest)
        finish(resultIntent)
    }

    override fun showFailure(cause: Exception) {
        Log.e("WaltDigitalCredentials", "Digital credential presentation failed (${cause::class.simpleName})", cause)
        submitting = false
        if (owner != null && (cause is CredentialStatusReviewChangedException || cause is PresentationReviewChangedException)) {
            statusReviewNotice = cause.message
            owner?.retry()
            // A changed picker decision also requires a fresh, explicit confirmation in the wallet.
            showReview()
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
