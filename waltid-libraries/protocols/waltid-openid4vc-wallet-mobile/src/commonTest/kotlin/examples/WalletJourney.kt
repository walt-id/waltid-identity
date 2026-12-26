package examples

// doc-snippet:start kotlin-receive-imports
import id.walt.wallet2.handlers.IssuanceBindingRequirement
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceMetadataProvenance
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import id.waltid.openid4vci.wallet.metadata.MetadataSignerTrustType
import id.walt.wallet2.mobile.issuance.offerSessionId
import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import id.walt.wallet2.handlers.WalletIssuanceSigningReview
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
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
// doc-snippet:start kotlin-trust-imports
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.wallet2.issuance.CredentialReceiptAuthority
import id.walt.wallet2.issuance.CredentialReceiptTrust
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.issuance.IssuanceConfiguration
import id.walt.wallet2.mobile.presentation.PresentationConfiguration
// doc-snippet:end kotlin-trust-imports
import id.walt.wallet2.consent.PaymentCredentialIssuer
import id.walt.wallet2.mobile.presentation.TransactionDataProfile
import id.walt.wallet2.handlers.PresentationReviewChangedException
import id.walt.wallet2.handlers.WalletIssuanceTransactionCode
import id.walt.wallet2.mobile.credentials.WalletCredential
import id.walt.wallet2.mobile.identity.SigningIdentityManager
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.mobile.identity.SigningIdentityState
import id.walt.wallet2.mobile.presentation.ClientIdentificationMethod
import id.walt.wallet2.mobile.presentation.PresentationCredentialOption
import id.walt.wallet2.mobile.presentation.PresentationDisclosureSelection
import id.walt.wallet2.mobile.presentation.PresentationPreview
import id.walt.wallet2.mobile.presentation.PresentationRequestAuthentication
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationRequest
import id.walt.wallet2.mobile.presentation.PresentationResult
import id.walt.wallet2.mobile.presentation.PresentationReview
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import id.walt.wallet2.mobile.WalletFailure

import id.walt.wallet2.mobile.migration.MigrationImportReview
import id.walt.wallet2.mobile.migration.MigrationItem
import id.walt.wallet2.mobile.migration.MigrationRestore
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import id.walt.wallet2.history.WalletReceipt
import id.walt.wallet2.history.WalletReceiptReview
import id.walt.wallet2.history.review
import id.walt.wallet2.mobile.ReportHandoff

// The host owns consent, a durable attempt marker and the last browser or platform handoff.
private interface Screen {
    // Offer discovery before creating a key. Return null when the holder declines setup.
    suspend fun chooseIdentity(manager: SigningIdentityManager, state: SigningIdentityState): SigningIdentityOperationResult?
    fun setup(result: SigningIdentityOperationResult)
    fun permits(session: IssuanceSession): Boolean
    suspend fun accept(session: IssuanceSession): Boolean
    suspend fun code(requirement: WalletIssuanceTransactionCode): String?
    suspend fun saveSession(session: IssuanceSession)
    suspend fun saveAuthorization(state: String, session: IssuanceSessionId, id: IssuanceAuthorizationId)
    suspend fun browser(url: String): String? // Only explicit cancellation returns null.
    suspend fun recordDelivery(
        session: IssuanceSessionId?, stored: List<String>, targets: Map<String, CredentialIssuanceTarget>,
        pending: List<DeferredIssuanceId>,
    )
    fun showIssuerWarning()
    fun show(outcome: WalletIssuanceOutcome)
    fun stored(credentials: List<WalletCredential>)
    suspend fun choose(preview: PresentationPreview): PresentationSelection?
    // Show the destination, disclosures (including any ID token subject), advisories and each item in review.transactions.
    suspend fun confirm(request: PresentationRequest, review: PresentationReview): Boolean
    suspend fun reportError(error: PresentationPreviewResult.Invalid): Boolean
    suspend fun notifyRefusal(): Boolean
    suspend fun recordAttempt()
    fun openAllowedUrl(url: String, before: kotlin.time.Instant?)
    fun submitIsolatedForm(html: String, before: kotlin.time.Instant?)
    fun checkVerifierSession()
    fun checkDelivery(status: Int?)
    fun reviewChanged()
}

// doc-snippet:start kotlin-trust
private fun walletConfiguration(
    walletId: String, issuer: String, sdJwtKey: String, documentSignerKey: String, verifierCA: String,
): WalletConfiguration {
    val authorities = listOf(
        CredentialReceiptAuthority.SdJwtVc(issuer, sdJwtKey),
        CredentialReceiptAuthority.Mdoc(issuer, documentSignerKey),
    )
    val verifierTrust = ClientIdTrustConfiguration(
        x509TrustAnchors = InMemoryTrustStore(listOf(X509CertificateUtil.parseCertificatePem(verifierCA))),
    )
    return WalletConfiguration(
        walletId = walletId,
        issuance = IssuanceConfiguration(receiptTrust = CredentialReceiptTrust(authorities)),
        presentation = PresentationConfiguration(verifierTrust = verifierTrust),
    )
}
// doc-snippet:end kotlin-trust

// The account owns the open wallet. Keep it available for pending writes and interrupted calls.
private suspend fun onOffer(
    wallet: Wallet, offer: String, registrationFor: (String) -> IssuanceClientRegistration, ui: Screen,
) {
    val manager = wallet.signingIdentity
    val identity = when (val state = manager.state()) {
        is SigningIdentityState.Active -> manager.initialize()
        else -> ui.chooseIdentity(manager, state) ?: return
    }
    if (identity !is SigningIdentityOperationResult.Active) {
        ui.setup(identity)
        return
    }
    receiveOffer(wallet, offer, registrationFor, ui)
}

// Start only for a new holder action. This can run on a later open of the same account.
private suspend fun onPresentationRequest(wallet: Wallet, request: String, ui: Screen) {
    ui.stored(wallet.credentials())
    // doc-snippet:start kotlin-review-submit
    when (val result = wallet.previewPresentation(request)) {
        is PresentationPreviewResult.Invalid -> {
            if (ui.reportError(result)) {
                ui.recordAttempt()
                ui.deliver(wallet.rejectPresentation(result.previewHandle))
            } else wallet.discardPresentationPreview(result.previewHandle)
        }
        is PresentationPreviewResult.Ready -> {
            val preview = result.preview
            val handle = preview.previewHandle
            try {
                val selection = ui.choose(preview)
                val review = selection?.let { wallet.reviewPresentation(handle, it) }
                when {
                    review != null && ui.confirm(preview.request, review) -> {
                        ui.recordAttempt()
                        ui.deliver(wallet.submitPresentation(review))
                    }
                    ui.notifyRefusal() -> {
                        ui.recordAttempt()
                        ui.deliver(wallet.rejectPresentation(handle))
                    }
                    else -> wallet.discardPresentationPreview(handle)
                }
            } catch (failure: Exception) {
                withContext(NonCancellable) { runCatching { wallet.discardPresentationPreview(handle) } }
                if (failure is CredentialStatusReviewChangedException || failure is PresentationReviewChangedException) {
                    ui.reviewChanged()
                } else throw failure
            }
        }
    }
    // doc-snippet:end kotlin-review-submit
}

// doc-snippet:start kotlin-present-delivery
private fun Screen.deliver(result: PresentationResult) {
    when (result) {
        is PresentationResult.OpenUrl -> openAllowedUrl(result.url, result.deliverBefore)
        is PresentationResult.SubmitForm -> submitIsolatedForm(result.html, result.deliverBefore)
        is PresentationResult.Acknowledged -> {
            result.redirectUrl?.let { openAllowedUrl(it, null) }
            checkVerifierSession()
        }
        is PresentationResult.HttpError -> checkDelivery(result.statusCode)
        is PresentationResult.Unconfirmed -> checkDelivery(result.statusCode)
    }
}
// doc-snippet:end kotlin-present-delivery


private suspend fun receiveOffer(
    wallet: Wallet, offerUrl: String, registrationFor: (String) -> IssuanceClientRegistration, ui: Screen,
) {
    // doc-snippet:start kotlin-receive-offer
    val session = wallet.startIssuance(IssuanceRequest(CredentialOfferInput.Uri(offerUrl)))
    ui.saveSession(session)
    if (!ui.permits(session) || !ui.accept(session)) {
        ui.received(wallet.cancelIssuance(session.id))
        return
    }
    val outcome = when (session) {
        is IssuanceSession.PreAuthorized -> {
            val clientId = if (session.requiresClientId())
                registrationFor(session.authorizationServer).clientId else null
            val code = session.transactionCode?.let { ui.code(it) ?: return }
            session.accept(transactionCode = code, clientId = clientId)
        }
        is IssuanceSession.AuthorizationCode -> {
            val authorization = session.beginAuthorization(registrationFor(session.authorizationServer))
            ui.saveAuthorization(authorization.request.state, session.id, authorization.id)
            val callback = ui.browser(authorization.request.url)
            if (callback == null) wallet.cancelIssuance(session.id) else authorization.complete(callback)
        }
    }
    ui.received(outcome)
    // doc-snippet:end kotlin-receive-offer
}

// doc-snippet:start kotlin-issuer-policy
private fun staffIssuance(
    metadataVerifier: CredentialIssuerMetadataTrustResolver, signingKeys: List<String>,
) = IssuanceConfiguration(
    metadataTrustResolver = metadataVerifier,
    receiptTrust = CredentialReceiptTrust(signingKeys.map {
        CredentialReceiptAuthority.SdJwtVc(
            credentialIssuer = "https://issuer.example", publicJwk = it,
            signedIssuer = "https://authority.example",
        )
    }),
)

private fun permitsStaffOffer(session: IssuanceSession): Boolean {
    val offer = session.offer
    val signer = offer.issuer.metadataProvenance as? WalletIssuanceMetadataProvenance.Signed ?: return false
    return offer.issuer.identifier == "https://issuer.example" &&
        session.authorizationServer == "https://login.example" &&
        signer.trustType == MetadataSignerTrustType.TRUSTED_ISSUER &&
        offer.credentials.isNotEmpty() && offer.credentials.all {
            it.format == "dc+sd-jwt" && it.vct == "https://issuer.example/staff" &&
                session.bindingRequirement(it) == IssuanceBindingRequirement.DirectKey
        }
}
// doc-snippet:end kotlin-issuer-policy

// doc-snippet:start kotlin-offer-input
private fun inlineOffer(json: String) = IssuanceRequest(CredentialOfferInput.InlineJson(json))

private fun registrationFor(server: String): IssuanceClientRegistration = when (server) {
    "https://login.example", "https://partner.example" ->
        IssuanceClientRegistration("wallet", "org.example.wallet:/shared")
    "https://regional.example" -> IssuanceClientRegistration(
        "regional-wallet", "org.example.wallet:/regional",
        dedicatedAuthorizationServer = "https://regional.example",
    )
    else -> error("No approved registration")
}
// doc-snippet:end kotlin-offer-input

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
        is WalletIssuanceOutcome.Stored -> recordDelivery(
            outcome.offerSessionId, outcome.credentialIds, outcome.storedTargets, emptyList(),
        )
        is WalletIssuanceOutcome.Deferred -> recordDelivery(
            outcome.offerSessionId, outcome.storedCredentialIds, outcome.storedTargets,
            outcome.credentials.map { it.deferredId },
        )
        is WalletIssuanceOutcome.Failed -> recordDelivery(
            outcome.offerSessionId, outcome.storedCredentialIds, outcome.storedTargets,
            outcome.deferredCredentials.map { it.deferredId },
        )
        is WalletIssuanceOutcome.Cancelled -> Unit
    }
    show(outcome)
    if (outcome is WalletIssuanceOutcome.Failed && outcome.error.code == WalletIssuanceErrorCode.ISSUER_NOT_TRUSTED) showIssuerWarning()
}
// doc-snippet:end kotlin-record-delivery

// doc-snippet:start kotlin-recent-results
private suspend fun savedCards(wallet: Wallet, sessionId: IssuanceSessionId): Set<String> {
    val results = wallet.recentIssuanceResults(sessionId)
    val saved = results.flatMap { it.storedCredentialIds }.toSet()
    return wallet.credentialSummaries().map { it.id }.intersect(saved)
}
// doc-snippet:end kotlin-recent-results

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

// doc-snippet:start kotlin-transactions
private fun transactionConfiguration(issuer: String, trustedPublicKey: String) =
    WalletConfiguration(
        preferredLocales = listOf("de-AT", "en"),
        presentation = PresentationConfiguration(
            transactionDataProfiles = listOf(
                TransactionDataProfile(
                    type = "urn:example:delivery",
                    detailsSchemaJson = """{"type":"object","required":["service"],"properties":{"service":{"enum":["post","pickup"]}},"additionalProperties":false}""",
                    displayName = "Delivery",
                ),
                TransactionDataProfile.payment(allowMdoc = true),
            ),
            paymentCredentialIssuers = listOf(PaymentCredentialIssuer(issuer, trustedPublicKey)),
        ),
    )
// doc-snippet:end kotlin-transactions

// doc-snippet:start kotlin-present-choice
private fun selection(
    chosen: List<Pair<PresentationCredentialOption, List<String>>>,
): PresentationSelection = PresentationSelection(
    credentials = chosen.map { (card, _) -> card.selection },
    disclosures = chosen.flatMap { (card, paths) ->
        paths.map { path -> PresentationDisclosureSelection(card.queryId, card.credential.id, path) }
    },
)
// doc-snippet:end kotlin-present-choice

// doc-snippet:start kotlin-verifier-policy
private fun mayReply(
    clientId: String, destination: String, authentication: PresentationRequestAuthentication,
): Boolean =
    authentication is PresentationRequestAuthentication.Authenticated &&
        authentication.clientIdentificationMethod == ClientIdentificationMethod.X509_SAN_DNS &&
        clientId == "x509_san_dns:bank.example" &&
        destination == "https://bank.example/wallet/response"
// doc-snippet:end kotlin-verifier-policy

// doc-snippet:start kotlin-read-offer
private suspend fun readOffer(
    wallet: Wallet,
    request: IssuanceRequest,
    showRetry: (String) -> Unit,
    log: (String) -> Unit,
): IssuanceSession? = try {
    wallet.startIssuance(request)
} catch (error: Exception) {
    val failure = WalletFailure.classify(error)
    if (failure != WalletFailure.network && failure != WalletFailure.timeout) throw error
    log("offer discovery ${failure.name}")
    showRetry("${failure.userMessage} Check your connection and try opening the offer again.")
    null
}
// doc-snippet:end kotlin-read-offer

// doc-snippet:start kotlin-wallet-migration
suspend fun exportWallet(wallet: Wallet, sink: Sink, passphrase: CharArray, includeHistory: Boolean,
                         chooseValues: suspend (List<MigrationItem>) -> Set<String>) {
    val review = wallet.reviewMigrationExport()
    review.export(chooseValues(review.items), passphrase, sink, includeHistory)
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

// doc-snippet:start kotlin-history-page
suspend fun presentationPaths(wallet: Wallet, entryId: String): List<List<String>>? {
    val entry = wallet.historyEntry(entryId) ?: return null
    val shared = entry.facts?.disclosed ?: entry.recordedPresentation?.presented
    return shared?.map { it.path }
}
// doc-snippet:end kotlin-history-page

// doc-snippet:start kotlin-history-report
suspend fun reviewReport(
    wallet: Wallet,
    id: String,
    confirm: suspend (WalletReceiptReview) -> Boolean,
): WalletReceipt? {
    val receipt = wallet.prepareHistoryReport(id)
    if (confirm(receipt.review())) return receipt
    wallet.recordReportHandoff(receipt.reportId, ReportHandoff.Cancelled)
    return null
}
// doc-snippet:end kotlin-history-report

// doc-snippet:start kotlin-history-purge
suspend fun deleteHistoryEntry(wallet: Wallet, id: String): Boolean =
    wallet.purgeHistoryEntry(id)
// doc-snippet:end kotlin-history-purge
