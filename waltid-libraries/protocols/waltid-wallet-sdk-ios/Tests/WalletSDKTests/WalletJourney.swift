import Foundation
import WalletSDK

// Implement these callbacks in the app. Render on the main actor and freeze each consent selection.
@MainActor private protocol JourneyScreen {
    func progress(_ event: WalletEvent)
    func setup(_ result: SigningIdentityOperationResult)
    func accept(_ offer: IssuanceOfferPreview) async -> Bool
    func code(_ requirement: IssuanceTransactionCode) async -> String
    func saveSession(_ id: IssuanceSessionID) async throws
    func saveAuthorization(_ id: IssuanceAuthorizationID) async throws
    func browser(_ url: URL) async throws -> URL? // Dismissal returns nil.
    func recordDelivery(stored: [String], pending: [DeferredIssuanceID]) async throws
    func show(_ outcome: IssuanceOutcome)
    func stored(_ credentials: [Credential])
    func choose(_ preview: PresentationPreview) async -> PresentationSelection
    func confirm(_ request: PresentationRequest, _ review: PresentationReview) async -> Bool
    func deliver(_ result: PresentationResult)
    func reviewChanged()
}

@MainActor private func walletJourney(offer: URL, request: URL, registrationFor: (String) throws -> IssuanceClientRegistration,
                                     trust: WalletClientIDTrustConfiguration, ui: any JourneyScreen) async throws {
    let config = WalletConfiguration(walletID: "member", presentation: .init(verifierTrust: trust))
    func useWallet(_ block: (Wallet) async throws -> Void) async throws {
        let wallet = try await Wallet(configuration: config)
        let observer = Task {
            for await event in await wallet.events { ui.progress(event) }
        }
        do {
            try await block(wallet)
        } catch {
            observer.cancel()
            await observer.value
            // Cleanup must still run if the app task was cancelled.
            try? await Task { try await wallet.close() }.value
            throw error
        }
        observer.cancel()
        await observer.value
        try await Task { try await wallet.close() }.value
    }

    try await useWallet { wallet in
        let identity = try await wallet.signingIdentity.initialize()
        guard case .active = identity else {
            ui.setup(identity)
            return
        }
        try await receiveOffer(wallet: wallet, offerURL: offer, registrationFor: registrationFor, ui: ui)
    }

    try await useWallet { wallet in
        ui.stored(try await wallet.credentials())
        switch try await wallet.previewPresentation(request: request) {
        case .invalid(let error):
            try await wallet.discardPresentationPreview(error.previewHandle)
        case .ready(let preview):
            let handle = preview.previewHandle
            do {
                // doc-snippet:start swift-review-submit
                let selection = await ui.choose(preview)
                let review = try await wallet.reviewPresentation(previewHandle: handle, selection: selection)
                // Show the destination, protection, claims, warnings and payment. Include the verifier's
                // stated intentToRetain for each mdoc element. If review.claims.idTokenSubject is present,
                // show the identifier and key and explain how reuse can link presentations.
                if await ui.confirm(preview.request, review) {
                    ui.deliver(try await wallet.submitPresentation(review))
                } else {
                    try await wallet.discardPresentationPreview(handle)
                }
                // doc-snippet:end swift-review-submit
            } catch WalletError.credentialStatusReviewChanged, WalletError.presentationReviewChanged {
                try? await wallet.discardPresentationPreview(handle)
                ui.reviewChanged()
            } catch {
                try? await Task { try await wallet.discardPresentationPreview(handle) }.value
                throw error
            }
        }
    }
}

@MainActor private func receiveOffer(wallet: Wallet, offerURL: URL,
                                    registrationFor: (String) throws -> IssuanceClientRegistration,
                                    ui: any JourneyScreen) async throws {
    // doc-snippet:start swift-receive-offer
    let session = try await wallet.startIssuance(.init(offer: offerURL))
    try await ui.saveSession(session.id)
    guard await ui.accept(session.offer) else {
        try await ui.received(wallet.cancelIssuance(sessionID: session.id))
        return
    }
    let outcome: IssuanceOutcome
    switch session.grant {
    case .preAuthorized(let grant):
        var code: String?
        if let requirement = grant.transactionCode { code = await ui.code(requirement) }
        let clientID = grant.clientIdentification == .clientIDRequired ? try registrationFor(grant.authorizationServer).clientID : nil
        outcome = try await grant.accept(transactionCode: code, clientID: clientID)
    case .authorizationCode(let grant):
        let authorization = try await grant.beginAuthorization(using: registrationFor(grant.authorizationServer))
        try await ui.saveAuthorization(authorization.id)
        if let callback = try await ui.browser(authorization.request.url) {
            outcome = try await authorization.complete(callback)
        } else {
            outcome = try await wallet.cancelIssuance(sessionID: session.id)
        }
    }
    try await ui.received(outcome)
    // doc-snippet:end swift-receive-offer
}

// doc-snippet:start swift-select-copies
private func twoCopies(configurationID: String) throws -> [IssuanceCredentialSelection] {
    [try IssuanceCredentialSelection(configurationID: configurationID, holders: .newKeys(count: 2))]
}
// doc-snippet:end swift-select-copies

// doc-snippet:start swift-record-delivery
private extension JourneyScreen {
    func received(_ outcome: IssuanceOutcome) async throws {
        switch outcome {
        case .stored(_, let ids):
            try await recordDelivery(stored: ids, pending: [])
        case .deferred(_, let ids, let pending), .failed(_, _, let ids, let pending):
            try await recordDelivery(stored: ids, pending: pending.map(\.id))
        case .cancelled:
            break
        }
        show(outcome)
    }
}
// doc-snippet:end swift-record-delivery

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
