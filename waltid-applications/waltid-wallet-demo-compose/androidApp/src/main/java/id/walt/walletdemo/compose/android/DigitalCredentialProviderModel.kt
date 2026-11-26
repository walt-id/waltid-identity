package id.walt.walletdemo.compose.android

import id.walt.wallet2.mobile.presentation.MobileWalletPresentationSelection
import id.walt.walletdemo.compose.logic.WalletDemoCredentialStatuses
import id.walt.walletdemo.compose.logic.WalletDemoStatusReadState
import id.walt.walletdemo.compose.logic.toDemoStatuses
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.retryWhen

import android.content.Intent
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.credentials.provider.ProviderGetCredentialRequest
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialProvider
import id.walt.wallet2.mobile.MobileWallet
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletAnnexCPreview
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletAnnexCRequest
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletAnnexCSubmission
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletDigitalCredentialPreview
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletDigitalCredentialProtocols
import id.walt.wallet2.mobile.presentation.MobileWalletPresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.MobileWalletPresentationDisclosureSelection
import id.walt.walletdemo.compose.logic.WalletDemoSharingReview
import id.walt.walletdemo.compose.logic.WalletDemoSharingSelection
import id.walt.walletdemo.compose.logic.createAndroidDemoMobileWallet
import id.walt.walletdemo.compose.logic.createAndroidDemoSharingSettingsStore
import id.walt.walletdemo.compose.logic.defaultCredentialSelection
import id.walt.walletdemo.compose.logic.toSharingReview
import id.walt.walletdemo.compose.logic.WalletDemoPaymentConsent
import id.walt.walletdemo.compose.logic.toDemoPaymentConsent
import id.walt.walletdemo.compose.logic.toDemoClaimReview
import id.walt.walletdemo.compose.logic.WalletDemoPreparedClaimReview

import android.content.Context
import id.walt.walletdemo.compose.logic.WalletDemoSharingReviewController
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class DigitalCredentialProviderModel(context: Context) : DigitalCredentialActivityModel() {
    var credentialStatuses by mutableStateOf(WalletDemoCredentialStatuses(readState = WalletDemoStatusReadState.Loading))
        private set
    var statusReviewNotice by mutableStateOf<String?>(null)
        private set
    private var statusWallet: MobileWallet? = null
    private var statusReviewEnabled = false
    private val context = context.applicationContext
    private val resultIntent = Intent()
    private var discardReview: (suspend () -> Unit)? = null
    private var submitReview: (suspend (WalletDemoSharingSelection) -> Unit)? = null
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
        val created = createAndroidDemoMobileWallet(context, config, ::interactionActivity)
        val wallet = created.wallet
        statusWallet = wallet
        created.bootstrap(config.selectedSigningProtection(context))
        val showPreview = createAndroidDemoSharingSettingsStore(context).showDcApiPresentationPreview()
        statusReviewEnabled = showPreview
        if (showPreview) {
            try { credentialStatuses = wallet.credentialStatusSnapshot().toDemoStatuses() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { credentialStatuses = credentialStatuses.copy(readState = WalletDemoStatusReadState.Unavailable) }
            scope.launch {
                wallet.credentialStatuses.retryWhen { cause, _ ->
                    if (cause is CancellationException) throw cause
                    credentialStatuses = credentialStatuses.copy(readState = WalletDemoStatusReadState.Unavailable)
                    statusReviewNotice = "Credential status is unavailable. Previous results are retained."
                    delay(5_000)
                    true
                }.collect {
                    if (!credentialStatuses.available) statusReviewNotice = null
                    credentialStatuses = it.toDemoStatuses()
                }
            }
        }
        if (input.request.protocol == MobileWalletDigitalCredentialProtocols.ISO_MDOC_ANNEX_C) {
            val request = wallet.annexCRequest(input.request)
            val preview = wallet.previewAnnexCPresentation(request)
            currentCoroutineContext().ensureActive()
            install(preview.toSharingReview(), "Share mobile document?", showPreview) { selection ->
                submitAnnexC(wallet, preview, request, selection, input.providerRequest)
            }
        } else {
            val preview = wallet.previewDigitalCredentialPresentationForClaimReview(input.request)
            discardReview = { wallet.discardDigitalCredentialPreview(preview.requestId) }
            currentCoroutineContext().ensureActive()
            install(preview.toSharingReview(), "Share digital credential?", showPreview,
                prepareClaimReview = { selection ->
                    wallet.reviewDigitalCredentialPresentation(
                        preview.requestId,
                        MobileWalletPresentationSelection(
                            credentials = selection.toCredentialSelections(),
                            disclosures = selection.toDisclosureSelections(),
                        ),
                    ).toDemoClaimReview()
                },
                preparePaymentConsent = { selection ->
                    wallet.prepareDigitalCredentialPaymentConsent(
                        preview.requestId,
                        MobileWalletPresentationSelection(
                            credentials = selection.toCredentialSelections(),
                            disclosures = selection.toDisclosureSelections(),
                        ),
                    )?.toDemoPaymentConsent()
                }) { selection -> submitDigitalCredential(wallet, preview, selection, input.providerRequest) }
        }
    }

    private suspend fun install(
        review: WalletDemoSharingReview,
        title: String,
        showPreview: Boolean,
        prepareClaimReview: (suspend (WalletDemoSharingSelection) -> WalletDemoPreparedClaimReview?)? = null,
        preparePaymentConsent: (suspend (WalletDemoSharingSelection) -> WalletDemoPaymentConsent?)? = null,
        submit: suspend (WalletDemoSharingSelection) -> Unit,
    ) {
        if (result != null || released) return
        this.title = title
        submitReview = submit
        if (showPreview) reviewController = WalletDemoSharingReviewController(review, scope, project = prepareClaimReview, prepare = preparePaymentConsent)
        else {
            // Preserve the user's existing preview preference and the SDK's consent guard.
            submitting = true
            submit(WalletDemoSharingSelection(credentials = review.defaultCredentialSelection()))
        }
    }

    fun submit(selection: WalletDemoSharingSelection) {
        val action = submitReview ?: return
        val current = reviewController?.selectionForSubmission() ?: return
        if (submitting || result != null || current != selection.copy(credentialStatusRevisions = current.credentialStatusRevisions)) return
        submitting = true
        statusReviewNotice = null
        perform { action(selection) }
    }

    fun cancel() {
        if (submitting) return
        if (failure == null) AndroidDigitalCredentialProvider.setCancellation(resultIntent)
        else AndroidDigitalCredentialProvider.setFailure(resultIntent)
        finish(resultIntent)
    }

    fun back() { if (!submitting) finish() }

    private suspend fun submitDigitalCredential(
        wallet: MobileWallet,
        preview: MobileWalletDigitalCredentialPreview,
        selection: WalletDemoSharingSelection,
        providerRequest: ProviderGetCredentialRequest,
    ) {
        val response = if (statusReviewEnabled) wallet.submitStatusReviewedDigitalCredentialPresentation(
            reviewedStatus = selection.credentialStatusRevisions,
            requestId = preview.requestId,
            selection = MobileWalletPresentationSelection(
                credentials = selection.toCredentialSelections(),
                disclosures = selection.toDisclosureSelections(),
            ),
            paymentConsentRevision = selection.paymentConsentRevision,
        )
        else wallet.submitDigitalCredentialPresentation(
            preview.requestId,
            MobileWalletPresentationSelection(
                credentials = selection.toCredentialSelections(),
                disclosures = selection.toDisclosureSelections(),
            ),
            paymentConsentRevision = selection.paymentConsentRevision,
        )
        currentCoroutineContext().ensureActive()
        AndroidDigitalCredentialProvider.setResponse(resultIntent, response, providerRequest)
        finish(resultIntent)
    }

    private suspend fun submitAnnexC(
        wallet: MobileWallet,
        preview: MobileWalletAnnexCPreview,
        request: MobileWalletAnnexCRequest,
        selection: WalletDemoSharingSelection,
        providerRequest: ProviderGetCredentialRequest,
    ) {
        val submission = MobileWalletAnnexCSubmission(
                requestId = preview.requestId,
                verifiedOrigin = preview.verifiedOrigin,
                deviceRequestBase64Url = requireNotNull(request.deviceRequestBase64Url),
                encryptionInfoBase64Url = requireNotNull(request.encryptionInfoBase64Url),
                selectedCredentialOptions = selection.toCredentialSelections(),
            )
        val response = if (statusReviewEnabled) wallet.submitStatusReviewedAnnexCPresentation(submission, selection.credentialStatusRevisions)
            else wallet.submitAnnexCPresentation(submission)
        currentCoroutineContext().ensureActive()
        AndroidDigitalCredentialProvider.setResponse(resultIntent, response, providerRequest)
        finish(resultIntent)
    }


    override fun showFailure(cause: Exception) {
        Log.e("WaltDigitalCredentials", "Digital credential presentation failed (${cause::class.simpleName})", cause)
        submitting = false
        if (cause is CredentialStatusReviewChangedException) { statusReviewNotice = cause.message; return }
        failure = cause.message ?: "The request could not be completed."
    }

    override suspend fun releaseRequest() {
        reviewController?.close()
        try {
            discardReview?.let { discard -> runCatching { discard() } }
        } finally {
            withContext(NonCancellable) { statusWallet?.close() }
        }
    }
}

private fun WalletDemoSharingSelection.toCredentialSelections(): List<MobileWalletPresentationCredentialSelection> =
    credentials.map { MobileWalletPresentationCredentialSelection(it.queryId, it.credentialId) }

private fun WalletDemoSharingSelection.toDisclosureSelections(): List<MobileWalletPresentationDisclosureSelection> =
    disclosures.map { MobileWalletPresentationDisclosureSelection(it.queryId, it.credentialId, it.path) }
