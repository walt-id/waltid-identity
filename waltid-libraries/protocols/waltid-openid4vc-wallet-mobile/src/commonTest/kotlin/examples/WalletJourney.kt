package examples

// doc-snippet:start kotlin-receive-imports
import id.walt.wallet2.handlers.IssuanceClientIdentification
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
// doc-snippet:end kotlin-receive-imports
// doc-snippet:start kotlin-resume-imports
import id.walt.wallet2.mobile.issuance.IssuanceAuthorizationId
// doc-snippet:end kotlin-resume-imports
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.wallet2.consent.PreparedPaymentConsent
import id.walt.wallet2.handlers.WalletIssuanceOfferPreview
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceTransactionCode
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.WalletFailure
import id.walt.wallet2.mobile.WalletEvent
import id.walt.wallet2.mobile.credentials.WalletCredential
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
import id.walt.wallet2.mobile.presentation.PresentationConfiguration
import id.walt.wallet2.mobile.presentation.PresentationPreview
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationResult
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.wallet2.mobile.presentation.ReviewedPresentationClaims
import id.walt.wallet2.status.WalletCredentialStatus
import id.walt.wallet2.mobile.migration.MigrationImportReview
import id.walt.wallet2.mobile.migration.MigrationItem
import id.walt.wallet2.mobile.migration.MigrationRestore
import kotlinx.coroutines.CancellationException
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The app implements these UI decisions for the holder.
private interface Screen {
    fun progress(event: WalletEvent)
    fun setup(result: SigningIdentityOperationResult)
    suspend fun accept(offer: WalletIssuanceOfferPreview): Boolean
    suspend fun code(requirement: WalletIssuanceTransactionCode): String
    suspend fun saveAuthorization(id: IssuanceAuthorizationId)
    suspend fun browser(url: String): String? // A closed browser returns null.
    fun received(outcome: WalletIssuanceOutcome)
    fun stored(credentials: List<WalletCredential>)
    suspend fun choose(preview: PresentationPreview): PresentationSelection
    suspend fun confirm(claims: ReviewedPresentationClaims, statuses: List<WalletCredentialStatus>, payment: PreparedPaymentConsent?): Boolean
    fun deliverPrepared(response: PresentationResult.Prepared)
    fun showVerifierOutcome(response: PresentationResult.Transmitted)
    fun showMessage(text: String)
    fun logEvent(name: String)
    fun checkOriginalVerifierTransaction()
    fun reviewChanged()
}

private fun Screen.deliver(result: PresentationResult) {
    // doc-snippet:start kotlin-presentation-recovery
    when (result) {
        is PresentationResult.Prepared -> deliverPrepared(result)
        is PresentationResult.Transmitted -> showVerifierOutcome(result)
        PresentationResult.DeliveryUncertain -> {
            showMessage("Delivery could not be confirmed. Check the original verifier transaction before trying again.")
            logEvent("wallet.presentation.delivery_uncertain")
            checkOriginalVerifierTransaction()
        }
    }
    // doc-snippet:end kotlin-presentation-recovery
}

private suspend fun walletJourney(openWallet: suspend (WalletConfiguration) -> Wallet, offer: String, request: String,
    registrationFor: (String) -> IssuanceClientRegistration,
    trust: ClientIdTrustConfiguration, ui: Screen) {
    val config = WalletConfiguration(walletId = "member", presentation = PresentationConfiguration(verifierTrust = trust))
    suspend fun useWallet(block: suspend (Wallet) -> Unit) = coroutineScope {
        val wallet = openWallet(config)
        val observer = launch { wallet.events.collect(ui::progress) }
        try {
            block(wallet)
        } finally {
            withContext(NonCancellable) {
                observer.cancelAndJoin()
                wallet.close()
            }
        }
    }

    useWallet { wallet ->
        val identity = wallet.signingIdentity.initialize()
        if (identity !is SigningIdentityOperationResult.Active) {
            ui.setup(identity)
            return@useWallet
        }
        receiveOffer(wallet, offer, registrationFor, ui)
    }

    // A later app session opens the same wallet and can present an already stored credential.
    useWallet { wallet ->
        ui.stored(wallet.credentials())
        when (val result = wallet.previewPresentation(request)) {
            is PresentationPreviewResult.Invalid -> wallet.discardPresentationPreview(result.previewHandle)
            is PresentationPreviewResult.Ready -> {
                val preview = result.preview
                val handle = preview.previewHandle
                try {
                    // doc-snippet:start kotlin-review-submit
                    val selection = ui.choose(preview)
                    val review = wallet.reviewPresentation(handle, selection)
                    if (ui.confirm(review.claims, review.statuses, review.payment)) {
                        ui.deliver(wallet.submitPresentation(review))
                    } else {
                        wallet.discardPresentationPreview(handle)
                    }
                    // doc-snippet:end kotlin-review-submit
                } catch (failure: Exception) {
                    // A failed submission can already have consumed the handle.
                    withContext(NonCancellable) { runCatching { wallet.discardPresentationPreview(handle) } }
                    if (failure is CancellationException) throw failure
                    when (WalletFailure.classify(failure)) {
                        WalletFailure.credentialStatusReviewChanged, WalletFailure.presentationReviewChanged -> ui.reviewChanged()
                        else -> throw failure
                    }
                }
            }
        }
    }
}

private suspend fun receiveOffer(
    wallet: Wallet, offerUrl: String, registrationFor: (String) -> IssuanceClientRegistration, ui: Screen,
) {
    // doc-snippet:start kotlin-receive-offer
    val session = wallet.startIssuance(IssuanceRequest(CredentialOfferInput.Uri(offerUrl)))
    if (!ui.accept(session.offer)) {
        ui.received(wallet.cancelIssuance(session.id))
        return
    }
    val outcome = when (session) {
        is IssuanceSession.PreAuthorized -> session.accept(
            transactionCode = session.transactionCode?.let { ui.code(it) },
            clientId = if (session.clientIdentification == IssuanceClientIdentification.CLIENT_ID_REQUIRED)
                registrationFor(session.authorizationServer).clientId else null,
        )
        is IssuanceSession.AuthorizationCode -> {
            val authorization = session.beginAuthorization(registrationFor(session.authorizationServer))
            ui.saveAuthorization(authorization.id)
            val callback = ui.browser(authorization.request.url)
            if (callback == null) wallet.cancelIssuance(session.id) else authorization.complete(callback)
        }
    }
    ui.received(outcome)
    // doc-snippet:end kotlin-receive-offer
}

// Called by the application's redirect handler after opening the same wallet.
private suspend fun completeSavedAuthorization(wallet: Wallet, savedID: String, callback: String): WalletIssuanceOutcome {
    // doc-snippet:start kotlin-resume-authorization
    val id = IssuanceAuthorizationId(savedID)
    return wallet.completeAuthorization(id, callback)
    // doc-snippet:end kotlin-resume-authorization
}

// doc-snippet:start kotlin-wallet-migration
suspend fun exportWallet(wallet: Wallet, sink: Sink, passphrase: CharArray,
                         chooseValues: suspend (List<MigrationItem>) -> Set<String>) {
    val review = wallet.reviewMigrationExport()
    review.export(chooseValues(review.items), passphrase, sink)
}

data class RestoreSelection(val itemIds: Set<String>, val restoreHistory: Boolean)

suspend fun importWallet(wallet: Wallet, source: Source, passphrase: CharArray,
                         choose: suspend (MigrationImportReview) -> RestoreSelection?): MigrationRestore? {
    val review = wallet.previewMigrationImport(source, passphrase)
    val selection = choose(review)
    if (selection == null) {
        review.discard()
        return null
    }
    return review.restore(selection.itemIds, selection.restoreHistory)
}
// doc-snippet:end kotlin-wallet-migration
