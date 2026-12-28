import Foundation
import WalletSDK

// Implement these callbacks in the app. Render on the main actor and freeze each consent selection.
@MainActor private protocol JourneyScreen {
    // Offer discovery before creating a key. Return nil when the holder declines setup.
    func chooseIdentity(_ manager: SigningIdentityManager, state: SigningIdentityState) async throws -> SigningIdentityOperationResult?
    func setup(_ result: SigningIdentityOperationResult)
    func permits(_ session: IssuanceSession) -> Bool
    func accept(_ session: IssuanceSession) async -> Bool
    func code(_ requirement: IssuanceTransactionCode) async -> String?
    func saveSession(_ session: IssuanceSession) async throws
    func saveAuthorization(state: String, session: IssuanceSessionID, id: IssuanceAuthorizationID) async throws
    func browser(_ url: URL) async throws -> URL? // Only explicit cancellation returns nil.
    func recordDelivery(session: IssuanceSessionID?, stored: [IssuedCredential], pending: [DeferredIssuanceID]) async throws
    func showIssuerWarning()
    func show(_ outcome: IssuanceOutcome)
    func stored(_ credentials: [Credential])
    func choose(_ preview: PresentationPreview) async -> PresentationSelection?
    func confirm(_ request: PresentationRequest, _ review: PresentationReview) async -> Bool
    func reportError(_ error: PresentationPreviewError) async -> Bool
    func notifyRefusal() async -> Bool
    func recordAttempt() async throws
    func openAllowedURL(_ url: URL, before: Date?)
    func submitIsolatedForm(_ html: String, before: Date?)
    func checkVerifierSession()
    func checkDelivery(_ status: Int?)
    func reviewChanged()
}

// doc-snippet:start swift-trust
private func walletConfiguration(
    walletID: String, issuer: URL, sdJWTKey: String, documentSignerKey: String, verifierCA: String
) -> WalletConfiguration {
    let authorities: [CredentialReceiptAuthority] = [
        .sdJwtVC(credentialIssuer: issuer, publicJWK: sdJWTKey),
        .mdoc(credentialIssuer: issuer, publicJWK: documentSignerKey),
    ]
    return WalletConfiguration(
        walletID: walletID,
        issuance: .init(receiptAuthorities: authorities),
        presentation: .init(verifierTrust: .init(x509TrustAnchorsPEM: [verifierCA]))
    )
}
// doc-snippet:end swift-trust

// The account owns the open wallet. Keep it available for pending writes and interrupted calls.
@MainActor private func onOffer(
    wallet: Wallet, offer: URL, registrationFor: (String) throws -> IssuanceClientRegistration, ui: any JourneyScreen
) async throws {
    let manager = await wallet.signingIdentity
    let state = try await manager.state()
    let identity: SigningIdentityOperationResult
    if case .active = state {
        identity = try await manager.initialize()
    } else {
        guard let chosen = try await ui.chooseIdentity(manager, state: state) else { return }
        identity = chosen
    }
    guard case .active = identity else {
        ui.setup(identity)
        return
    }
    try await receiveOffer(wallet: wallet, offerURL: offer, registrationFor: registrationFor, ui: ui)
}

// Start only for a new holder action. This can run on a later open of the same account.
@MainActor private func onPresentationRequest(wallet: Wallet, request: URL, ui: any JourneyScreen) async throws {
    ui.stored(try await wallet.credentials())
    // doc-snippet:start swift-review-submit
    switch try await wallet.previewPresentation(request: request) {
    case .invalid(let error):
        if await ui.reportError(error) {
            try await ui.recordAttempt()
            ui.deliver(try await wallet.rejectPresentation(previewHandle: error.previewHandle))
        } else {
            try await wallet.discardPresentationPreview(error.previewHandle)
        }
    case .ready(let preview):
        let handle = preview.previewHandle
        do {
            if let selection = await ui.choose(preview) {
                let review = try await wallet.reviewPresentation(previewHandle: handle, selection: selection)
                if await ui.confirm(preview.request, review) {
                    try await ui.recordAttempt()
                    ui.deliver(try await wallet.submitPresentation(review))
                    return
                }
            }
            if await ui.notifyRefusal() {
                try await ui.recordAttempt()
                ui.deliver(try await wallet.rejectPresentation(previewHandle: handle))
            } else {
                try await wallet.discardPresentationPreview(handle)
            }
        } catch WalletError.credentialStatusReviewChanged, WalletError.presentationReviewChanged {
            try? await wallet.discardPresentationPreview(handle)
            ui.reviewChanged()
        } catch {
            try? await Task { try await wallet.discardPresentationPreview(handle) }.value
            throw error
        }
    }
    // doc-snippet:end swift-review-submit
}

// doc-snippet:start swift-present-delivery
private extension JourneyScreen {
    func deliver(_ result: PresentationResult) {
        switch result {
        case .openURL(let url, let deadline):
            openAllowedURL(url, before: deadline)
        case .submitForm(let html, let deadline):
            submitIsolatedForm(html, before: deadline)
        case .acknowledged(_, let redirect):
            if let redirect { openAllowedURL(redirect, before: nil) }
            checkVerifierSession()
        case .httpError(let status, _):
            checkDelivery(status)
        case .unconfirmed(let status):
            checkDelivery(status)
        }
    }
}
// doc-snippet:end swift-present-delivery


@MainActor private func receiveOffer(wallet: Wallet, offerURL: URL,
                                    registrationFor: (String) throws -> IssuanceClientRegistration,
                                    ui: any JourneyScreen) async throws {
    // doc-snippet:start swift-receive-offer
    let session = try await wallet.startIssuance(.init(offer: offerURL))
    try await ui.saveSession(session)
    guard ui.permits(session), await ui.accept(session) else {
        try await ui.received(wallet.cancelIssuance(sessionID: session.id))
        return
    }
    let outcome: IssuanceOutcome
    switch session.grant {
    case .preAuthorized(let grant):
        let clientID = grant.requiresClientID() ? try registrationFor(grant.authorizationServer).clientID : nil
        var code: String?
        if let requirement = grant.transactionCode {
            guard let entered = await ui.code(requirement) else { return }
            code = entered
        }
        outcome = try await grant.accept(transactionCode: code, clientID: clientID)
    case .authorizationCode(let grant):
        let authorization = try await grant.beginAuthorization(using: registrationFor(grant.authorizationServer))
        try await ui.saveAuthorization(state: authorization.request.state, session: session.id, id: authorization.id)
        if let callback = try await ui.browser(authorization.request.url) {
            outcome = try await authorization.complete(callback)
        } else {
            outcome = try await wallet.cancelIssuance(sessionID: session.id)
        }
    }
    try await ui.received(outcome)
    // doc-snippet:end swift-receive-offer
}

// doc-snippet:start swift-issuer-policy
private func staffIssuance(
    metadataVerifier: any IssuerMetadataTrustResolver, signingKeys: [String]
) -> WalletConfiguration.Issuance {
    .init(
        metadataTrustResolver: metadataVerifier,
        receiptAuthorities: signingKeys.map {
            .sdJwtVC(credentialIssuer: URL(string: "https://issuer.example")!, publicJWK: $0,
                     signedIssuer: "https://authority.example")
        }
    )
}

private func permitsStaffOffer(_ session: IssuanceSession) -> Bool {
    let offer = session.offer
    let server: String
    switch session.grant {
    case .preAuthorized(let grant): server = grant.authorizationServer
    case .authorizationCode(let grant): server = grant.authorizationServer
    }
    guard case .signed(let signer) = offer.issuer.metadataProvenance else { return false }
    return offer.issuer.identifier == "https://issuer.example" &&
        server == "https://login.example" &&
        signer.trustType == .trustedIssuer &&
        !offer.credentials.isEmpty && offer.credentials.allSatisfy {
            $0.format == "dc+sd-jwt" && $0.vct == "https://issuer.example/staff" &&
                session.bindingRequirement(for: $0) == .directKey
        }
}
// doc-snippet:end swift-issuer-policy

// doc-snippet:start swift-offer-input
private func inlineOffer(_ json: String) throws -> IssuanceRequest {
    guard let encoded = json.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
          let url = URL(string: "openid-credential-offer://?credential_offer=\(encoded)") else {
        throw WalletError.invalidInput("Invalid inline offer")
    }
    return IssuanceRequest(offer: url)
}

private func registrationFor(_ server: String) throws -> IssuanceClientRegistration {
    switch server {
    case "https://login.example", "https://partner.example":
        return .init(clientID: "wallet", redirectURI: URL(string: "org.example.wallet:/shared")!)
    case "https://regional.example":
        return .init(clientID: "regional-wallet", redirectURI: URL(string: "org.example.wallet:/regional")!,
                     dedicatedAuthorizationServer: "https://regional.example")
    default:
        throw WalletError.invalidInput("No approved registration")
    }
}
// doc-snippet:end swift-offer-input

// doc-snippet:start swift-select-copies
private func twoCopies(configurationID: String) throws -> [IssuanceCredentialSelection] {
    [try IssuanceCredentialSelection(configurationID: configurationID, holders: .newKeys(count: 2))]
}
// doc-snippet:end swift-select-copies

// doc-snippet:start swift-record-delivery
private extension JourneyScreen {
    func received(_ outcome: IssuanceOutcome) async throws {
        switch outcome {
        case .stored(let owner, let saved):
            try await recordDelivery(session: owner, stored: saved, pending: [])
        case .deferred(let owner, let saved, let pending):
            try await recordDelivery(session: owner, stored: saved, pending: pending.map(\.id))
        case .failed(let owner, _, let saved, let pending):
            try await recordDelivery(session: owner, stored: saved, pending: pending.map(\.id))
        case .cancelled:
            break
        }
        show(outcome)
        if case .failed(_, let error, _, _) = outcome, error.code == .issuerNotTrusted { showIssuerWarning() }
    }
}
// doc-snippet:end swift-record-delivery

// doc-snippet:start swift-recent-results
private func savedCards(wallet: Wallet, sessionID: IssuanceSessionID) async throws -> Set<String> {
    let results = try await wallet.recentIssuanceResults(sessionID: sessionID)
    let saved = Set(results.flatMap(\.storedCredentialIDs))
    let current = try await wallet.credentialSummaries()
    return saved.intersection(current.map(\.id))
}
// doc-snippet:end swift-recent-results

// doc-snippet:start swift-resume-delivery
@MainActor private func resumeDelivery(wallet: Wallet, id: DeferredIssuanceID, ui: any JourneyScreen) async throws {
    let pending = try await wallet.listDeferredIssuance()
    guard let item = pending.first(where: { $0.id == id }) else { return }
    switch item.status {
    case .awaitingIssuer, .awaitingLocalSave:
        try await ui.received(wallet.resumeDeferredIssuance(id))
    case .unresolved, .remoteOutcomeUncertain, .storageOutcomeUncertain:
        return
    }
}
// doc-snippet:end swift-resume-delivery

// Called by the application's redirect handler after opening the same wallet.
private func completeSavedAuthorization(wallet: Wallet, savedID: String, callback: URL) async throws -> IssuanceOutcome {
    // doc-snippet:start swift-resume-authorization
    guard let id = IssuanceAuthorizationID(rawValue: savedID) else {
        throw WalletError.invalidInput("Invalid saved authorization ID")
    }
    return try await wallet.completeAuthorization(id, callback: callback)
    // doc-snippet:end swift-resume-authorization
}

// doc-snippet:start swift-resume-signing
@MainActor private func decideSigning(
    wallet: Wallet, sessionID: IssuanceSessionID,
    confirm: (IssuanceSigningReview) async -> Bool
) async throws -> IssuanceOutcome? {
    guard let review = try await wallet.pendingIssuanceSigning(sessionID) else { return nil }
    if await confirm(review) {
        return try await wallet.retryIssuanceSigning(sessionID: sessionID)
    }
    return try await wallet.declineIssuanceSigning(sessionID: sessionID)
}
// doc-snippet:end swift-resume-signing

// doc-snippet:start swift-transactions
private func transactionConfiguration(issuer: String, trustedPublicKey: String) -> WalletConfiguration {
    WalletConfiguration(
        presentation: .init(
            transactionDataProfiles: [
                .custom(
                    type: "urn:example:delivery",
                    detailsSchemaJSON: #"{"type":"object","required":["service"],"properties":{"service":{"enum":["post","pickup"]}},"additionalProperties":false}"#,
                    displayName: "Delivery"
                ),
                .payment(allowMdoc: true)
            ],
            paymentCredentialIssuers: [.init(issuer: issuer, publicJWKJSON: trustedPublicKey)]
        ),
        preferredLocales: ["de-AT", "en"]
    )
}
// doc-snippet:end swift-transactions

// doc-snippet:start swift-present-choice
private func selection(
    _ chosen: [(PresentationCredentialOption, [String])]
) -> PresentationSelection {
    PresentationSelection(
        credentials: chosen.map { $0.0.selection },
        disclosures: chosen.flatMap { card, paths in
            paths.map { PresentationDisclosureSelection(queryID: card.queryID, credentialID: card.credential.id, path: $0) }
        }
    )
}
// doc-snippet:end swift-present-choice

// doc-snippet:start swift-verifier-policy
private func mayReply(
    clientID: String, destination: URL, authentication: PresentationRequestAuthentication
) -> Bool {
    guard case .authenticated(_, _, _, .x509SanDNS) = authentication else { return false }
    return clientID == "x509_san_dns:bank.example" &&
        destination.absoluteString == "https://bank.example/wallet/response"
}
// doc-snippet:end swift-verifier-policy

// doc-snippet:start swift-read-offer
@MainActor private func readOffer(
    wallet: Wallet,
    request: IssuanceRequest,
    showRetry: (String) -> Void,
    log: (String) -> Void
) async throws -> IssuanceSession? {
    do {
        return try await wallet.startIssuance(request)
    } catch let error as WalletError where error == .network || error == .timeout {
        log(error == .network ? "offer discovery network" : "offer discovery timeout")
        showRetry("\(error.localizedDescription) Check your connection and try opening the offer again.")
        return nil
    }
}
// doc-snippet:end swift-read-offer

// doc-snippet:start swift-wallet-migration
func exportWallet(_ wallet: Wallet, to url: URL, passphrase: String, includeHistory: Bool,
                  chooseValues: ([MigrationItem]) async -> Set<String>) async throws {
    let review = try await wallet.reviewMigrationExport()
    let selected = await chooseValues(review.items)
    try await review.export(includingValuesFor: selected, includeHistory: includeHistory, passphrase: passphrase, to: url)
}

func importWallet(_ wallet: Wallet, from url: URL, passphrase: String,
                  choose: (MigrationImportReview) async -> (itemIDs: Set<String>, restoreHistory: Bool)?) async throws -> MigrationRestore? {
    let review = try await wallet.previewMigrationImport(from: url, passphrase: passphrase)
    guard let selection = await choose(review) else {
        await review.discard()
        return nil
    }
    return try await review.restore(itemIDs: selection.itemIDs, restoreHistory: selection.restoreHistory)
}
// doc-snippet:end swift-wallet-migration

// doc-snippet:start swift-history-page
func presentationPaths(_ wallet: Wallet, entryID: String) async throws -> [[String]]? {
    guard let entry = try await wallet.historyEntry(id: entryID)?.entry else { return nil }
    let shared = entry.facts?.disclosed ?? entry.recordedPresentation?.presented
    return shared?.map { $0.path }
}
// doc-snippet:end swift-history-page

// doc-snippet:start swift-history-report
func reviewReport(
    _ wallet: Wallet,
    id: String,
    confirm: (WalletTransactionReceipt.Review) async -> Bool
) async throws -> WalletTransactionReceipt? {
    let receipt = try await wallet.prepareHistoryReport(id: id)
    if await confirm(receipt.review) { return receipt }
    try await wallet.recordReportHandoff(reportID: receipt.reportID, handoff: .cancelled)
    return nil
}
// doc-snippet:end swift-history-report

// doc-snippet:start swift-history-purge
func deleteHistoryEntry(_ wallet: Wallet, id: String) async throws -> Bool {
    try await wallet.purgeHistoryEntry(id: id)
}
// doc-snippet:end swift-history-purge
