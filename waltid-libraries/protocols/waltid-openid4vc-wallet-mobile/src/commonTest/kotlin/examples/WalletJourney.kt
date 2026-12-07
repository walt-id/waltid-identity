package examples

// doc-snippet:start kotlin-receive-imports
import id.walt.wallet2.handlers.IssuanceClientIdentification
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceSigningReview
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.issuance.IssuanceSessionId
// doc-snippet:end kotlin-receive-imports
// doc-snippet:start kotlin-delivery-imports
import id.walt.wallet2.handlers.WalletIssuanceContinuationStatus
import id.walt.wallet2.mobile.issuance.DeferredIssuanceId
import id.walt.wallet2.mobile.issuance.IssuanceCredentialSelection
import id.walt.wallet2.mobile.issuance.IssuanceHolders
import id.walt.wallet2.mobile.issuance.deferredId
// doc-snippet:end kotlin-delivery-imports
// doc-snippet:start kotlin-resume-imports
import id.walt.wallet2.mobile.issuance.IssuanceAuthorizationId
// doc-snippet:end kotlin-resume-imports
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.wallet2.handlers.PresentationReviewChangedException
import id.walt.wallet2.handlers.WalletIssuanceOfferPreview
import id.walt.wallet2.handlers.WalletIssuanceTransactionCode
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.WalletEvent
import id.walt.wallet2.mobile.credentials.WalletCredential
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
import id.walt.wallet2.mobile.presentation.PresentationConfiguration
import id.walt.wallet2.mobile.presentation.PresentationPreview
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationRequest
import id.walt.wallet2.mobile.presentation.PresentationResult
import id.walt.wallet2.mobile.presentation.PresentationReview
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The app implements these UI decisions and delivers each Prepared or Transmitted result.
private interface Screen {
    fun progress(event: WalletEvent)
    fun setup(result: SigningIdentityOperationResult)
    suspend fun accept(offer: WalletIssuanceOfferPreview): Boolean
    suspend fun code(requirement: WalletIssuanceTransactionCode): String
    suspend fun saveSession(id: IssuanceSessionId)
    suspend fun saveAuthorization(id: IssuanceAuthorizationId)
    suspend fun browser(url: String): String? // A closed browser returns null.
    suspend fun recordDelivery(stored: List<String>, pending: List<DeferredIssuanceId>)
    fun show(outcome: WalletIssuanceOutcome)
    fun stored(credentials: List<WalletCredential>)
    suspend fun choose(preview: PresentationPreview): PresentationSelection
    // Show the destination, disclosures (including any ID token subject), advisories and payment.
    suspend fun confirm(request: PresentationRequest, review: PresentationReview): Boolean
    fun deliver(result: PresentationResult)
    fun reviewChanged()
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
                    if (ui.confirm(preview.request, review)) {
                        ui.deliver(wallet.submitPresentation(review))
                    } else {
                        wallet.discardPresentationPreview(handle)
                    }
                    // doc-snippet:end kotlin-review-submit
                } catch (failure: Exception) {
                    // A failed submission can already have consumed the handle.
                    withContext(NonCancellable) { runCatching { wallet.discardPresentationPreview(handle) } }
                    if (failure is CredentialStatusReviewChangedException || failure is PresentationReviewChangedException) ui.reviewChanged() else throw failure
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
    ui.saveSession(session.id)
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

// doc-snippet:start kotlin-select-copies
private fun twoCopies(configurationId: String) = listOf(
    IssuanceCredentialSelection(
        credentialConfigurationId = configurationId,
        holders = IssuanceHolders.NewKeys(count = 2),
    ),
)
// doc-snippet:end kotlin-select-copies

// doc-snippet:start kotlin-record-delivery
private suspend fun Screen.received(outcome: WalletIssuanceOutcome) {
    when (outcome) {
        is WalletIssuanceOutcome.Stored -> recordDelivery(outcome.credentialIds, emptyList())
        is WalletIssuanceOutcome.Deferred -> recordDelivery(
            outcome.storedCredentialIds, outcome.credentials.map { it.deferredId },
        )
        is WalletIssuanceOutcome.Failed -> recordDelivery(
            outcome.storedCredentialIds, outcome.deferredCredentials.map { it.deferredId },
        )
        is WalletIssuanceOutcome.Cancelled -> Unit
    }
    show(outcome)
}
// doc-snippet:end kotlin-record-delivery

// doc-snippet:start kotlin-resume-delivery
private suspend fun resumeDelivery(wallet: Wallet, id: DeferredIssuanceId, ui: Screen) {
    val item = wallet.listDeferredIssuance().firstOrNull { it.deferredId == id } ?: return
    when (item.status) {
        WalletIssuanceContinuationStatus.AWAITING_ISSUER,
        WalletIssuanceContinuationStatus.AWAITING_LOCAL_SAVE -> {
            ui.received(wallet.resumeDeferredIssuance(id))
        }
        WalletIssuanceContinuationStatus.UNRESOLVED,
        WalletIssuanceContinuationStatus.REMOTE_OUTCOME_UNCERTAIN,
        WalletIssuanceContinuationStatus.STORAGE_OUTCOME_UNCERTAIN -> return
    }
}
// doc-snippet:end kotlin-resume-delivery

// Called by the application's redirect handler after opening the same wallet.
private suspend fun completeSavedAuthorization(wallet: Wallet, savedID: String, callback: String): WalletIssuanceOutcome {
    // doc-snippet:start kotlin-resume-authorization
    val id = IssuanceAuthorizationId(savedID)
    return wallet.completeAuthorization(id, callback)
    // doc-snippet:end kotlin-resume-authorization
}

// doc-snippet:start kotlin-resume-signing
private suspend fun decideSigning(
    wallet: Wallet,
    sessionId: IssuanceSessionId,
    confirm: suspend (WalletIssuanceSigningReview) -> Boolean,
): WalletIssuanceOutcome? {
    val review = wallet.pendingIssuanceSigning(sessionId) ?: return null
    return if (confirm(review)) {
        wallet.retryIssuanceSigning(sessionId)
    } else {
        wallet.declineIssuanceSigning(sessionId)
    }
}
// doc-snippet:end kotlin-resume-signing
