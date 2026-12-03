import Foundation
// doc-snippet:start swift-wallet-persistence
import WalletSDK

func openWithDatabaseKey(_ provider: any DatabaseEncryptionKeyProvider) async throws -> Wallet {
    try await Wallet(configuration: .init(walletID: "member",
        persistence: .init(databaseKeySource: .provided(provider))))
}

func openWithHostStore(_ store: any HostWalletStore) async throws -> Wallet {
    try await Wallet(configuration: .init(walletID: "member", persistence: .hostManaged(store)))
}
// doc-snippet:end swift-wallet-persistence

// Implement these callbacks in the app. Render on the main actor and freeze each consent selection.
@MainActor private protocol JourneyScreen {
    func progress(_ event: WalletEvent)
    func setup(_ result: SigningIdentityOperationResult)
    func accept(_ offer: IssuanceOfferPreview) async -> Bool
    func code(_ requirement: IssuanceTransactionCode) async -> String
    func saveAuthorization(_ id: IssuanceAuthorizationID) async throws
    func browser(_ url: URL) async throws -> URL? // Dismissal returns nil.
    func received(_ outcome: IssuanceOutcome)
    func stored(_ credentials: [Credential])
    func choose(_ preview: PresentationPreview) async -> PresentationSelection
    func confirm(_ claims: ReviewedPresentationClaims, _ warnings: [CredentialStatusRecord], _ payment: PaymentConsent?) async -> Bool
    func deliverPrepared(_ response: PresentationResult.Prepared)
    func showVerifierOutcome(_ response: PresentationResult.Transmitted)
    func showMessage(_ text: String)
    func logEvent(_ name: String)
    func checkOriginalVerifierTransaction()
    func reviewChanged()
}

private extension JourneyScreen {
    func deliver(_ result: PresentationResult) {
        // doc-snippet:start swift-presentation-recovery
        switch result {
        case .prepared(let response): deliverPrepared(response)
        case .transmitted(let response): showVerifierOutcome(response)
        case .deliveryUncertain:
            showMessage("Delivery could not be confirmed. Check the original verifier transaction before trying again.")
            logEvent("wallet.presentation.delivery_uncertain")
            checkOriginalVerifierTransaction()
        }
        // doc-snippet:end swift-presentation-recovery
    }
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
                if await ui.confirm(review.claims, review.statuses, review.payment) {
                    ui.deliver(try await wallet.submitPresentation(review))
                } else {
                    try await wallet.discardPresentationPreview(handle)
                }
                // doc-snippet:end swift-review-submit
            } catch {
                try? await Task { try await wallet.discardPresentationPreview(handle) }.value
                guard let failure = error as? WalletError else { throw error }
                switch failure {
                case .credentialStatusReviewChanged, .presentationReviewChanged:
                    ui.reviewChanged()
                default:
                    throw failure
                }
            }
        }
    }
}

@MainActor private func receiveOffer(wallet: Wallet, offerURL: URL,
                                    registrationFor: (String) throws -> IssuanceClientRegistration,
                                    ui: any JourneyScreen) async throws {
    // doc-snippet:start swift-receive-offer
    let session = try await wallet.startIssuance(.init(offer: offerURL))
    guard await ui.accept(session.offer) else {
        ui.received(try await wallet.cancelIssuance(sessionID: session.id))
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
    ui.received(outcome)
    // doc-snippet:end swift-receive-offer
}

// Called by the application's redirect handler after opening the same wallet.
private func completeSavedAuthorization(wallet: Wallet, savedID: String, callback: URL) async throws -> IssuanceOutcome {
    // doc-snippet:start swift-resume-authorization
    guard let id = IssuanceAuthorizationID(rawValue: savedID) else {
        throw WalletError.invalidInput("Invalid saved authorization ID")
    }
    return try await wallet.completeAuthorization(id, callback: callback)
    // doc-snippet:end swift-resume-authorization
}

// doc-snippet:start swift-wallet-migration
func exportWallet(_ wallet: Wallet, to url: URL, passphrase: String,
                  chooseValues: ([MigrationItem]) async -> Set<String>) async throws {
    let review = try await wallet.reviewMigrationExport()
    let selected = await chooseValues(review.items)
    try await review.export(includingValuesFor: selected, passphrase: passphrase, to: url)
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
