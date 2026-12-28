import Foundation
import WalletSDK

struct DeliveryResult: Sendable {
    let id: DeferredIssuanceID
    let saved: [String]
    let complete: Bool
}

struct ReviewedIssuanceOffer: Sendable {
    let id: IssuanceSessionID
    let offer: IssuanceOfferPreview
}

struct RestoredIssuanceReview: Sendable {
    let offer: IssuanceOfferPreview
    let copyCounts: [String: Int]
}

struct ReviewedOfferUnavailable: Error {}
struct ReviewedOfferReadFailure: Error { let failure: WalletError }

struct BrowserIssuanceRequest: Sendable {
    let id: IssuanceAuthorizationID
    let request: IssuanceAuthorization
}


protocol WalletClient {
    func migrationWallet() async throws -> Wallet
    func reviewPresentation(_ handle: PresentationPreviewHandle, selection: PresentationSelection, did: String?) async throws -> DemoPresentationReview
    func credentialStatusUpdates() async throws -> AsyncThrowingStream<CredentialStatusSnapshot, Error>
    func credentialStatusSnapshot() async throws -> CredentialStatusSnapshot?
    func reconcileBackgroundStatus(automaticChecks: Bool, resumePaused: Bool) async throws -> CredentialStatusMaintenanceEnrollment?
    func setBackgroundStatusPreference(_ preference: CredentialStatusMaintenancePreference) async throws -> CredentialStatusMaintenanceEnrollment?
    func invalidateCredentialStatusSnapshot() async throws
    func refreshCredentialStatuses(ids: [String]?, force: Bool) async throws -> [CredentialStatusRefreshResult]
    func acknowledgeCredentialStatusNotice(credentialID: String, version: String) async throws
    func signingIdentityManager() async throws -> SigningIdentityManager?
    func bootstrap(signingProtection: WalletDemoSigningProtection) async throws -> WalletDemoBootstrapResult
    func signingProtectionAvailability(
        _ signingProtection: WalletDemoSigningProtection
    ) async throws -> WalletDemoSigningProtectionAvailability
    func credentialSummaries() async throws -> [CredentialSummary]
    func credential(id: String) async throws -> Credential?
    func listDeferredIssuance() async throws -> [DeferredCredential]
    func deliveryResults(_ sessionID: IssuanceSessionID) async throws -> [DeliveryResult]
    func issuanceReviewState(sessionID: IssuanceSessionID) async throws -> IssuanceReviewState
    func startIssuance(_ request: IssuanceRequest) async throws -> ReviewedIssuanceOffer
    func beginAuthorizationIssuance(sessionID: IssuanceSessionID, credentials: [IssuanceCredentialSelection]?) async throws -> BrowserIssuanceRequest
    func continuePreAuthorizedIssuance(sessionID: IssuanceSessionID, transactionCode: String?, credentials: [IssuanceCredentialSelection]?) async throws -> IssuanceOutcome
    func completeAuthorization(_ authorizationID: IssuanceAuthorizationID, callback: URL) async throws -> IssuanceOutcome
    func pendingReview(_ id: IssuanceSessionID, retry: IssuanceRetry) async throws -> RestoredIssuanceReview?
    func approveSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome
    func declineSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome
    func cancelIssuance(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome
    func resumeDeferredIssuance(_ id: DeferredIssuanceID) async throws -> IssuanceOutcome
    func previewPresentation(request: URL) async throws -> PresentationPreviewResult
    func rejectPresentation(previewHandle: PresentationPreviewHandle) async throws -> PresentationResult
    func discardPresentationPreview(_ previewHandle: PresentationPreviewHandle) async throws
    func deleteCredential(id: String) async throws -> Bool
    func deleteLocalData() async throws
}

extension WalletClient {
    func deliveryResults(_ sessionID: IssuanceSessionID) async throws -> [DeliveryResult] { [] }
    func issuanceReviewState(sessionID: IssuanceSessionID) async throws -> IssuanceReviewState { .unavailable }
    func pendingReview(_ id: IssuanceSessionID, retry: IssuanceRetry) async throws -> RestoredIssuanceReview? { nil }
    func approveSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome { throw WalletError.invalidInput("Signing approval unavailable") }
    func declineSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome { throw WalletError.invalidInput("Signing decline unavailable") }
    func migrationWallet() async throws -> Wallet { throw WalletError.internalFailure("Wallet migration is unavailable") }

    func reconcileBackgroundStatus(automaticChecks: Bool, resumePaused: Bool) async throws -> CredentialStatusMaintenanceEnrollment? { nil }
    func setBackgroundStatusPreference(_ preference: CredentialStatusMaintenancePreference) async throws -> CredentialStatusMaintenanceEnrollment? { nil }
    func invalidateCredentialStatusSnapshot() async throws {}

    func credentialStatusUpdates() async throws -> AsyncThrowingStream<CredentialStatusSnapshot, Error> { AsyncThrowingStream { $0.finish() } }
    func credentialStatusSnapshot() async throws -> CredentialStatusSnapshot? { nil }
    func refreshCredentialStatuses(ids: [String]?, force: Bool) async throws -> [CredentialStatusRefreshResult] { [] }
    func acknowledgeCredentialStatusNotice(credentialID: String, version: String) async throws {}
    func signingIdentityManager() async throws -> SigningIdentityManager? { nil }
}

@MainActor
final class SDKWalletClient: WalletClient {
    init(configuration: Result<WalletConfiguration, Error>) {
        self.configuration = configuration
    }

    deinit {
        guard let wallet = cachedWallet else { return }
        // A scene can disappear while a borrowed signing manager finishes an operation.
        // Keep this handle until close is admitted so a replacement scene can reset the wallet.
        Task {
            while true {
                do {
                    try await wallet.close()
                    return
                } catch WalletError.storageInUse {
                    try await Task.sleep(nanoseconds: 250_000_000)
                } catch {
                    NSLog("Could not close the demo wallet after scene teardown.")
                    return
                }
            }
        }
    }

    func reviewPresentation(_ handle: PresentationPreviewHandle, selection: PresentationSelection, did: String?) async throws -> DemoPresentationReview {
        let wallet = try await wallet()
        let review = try await wallet.reviewPresentation(previewHandle: handle, selection: selection, did: did)
        return DemoPresentationReview(claims: review.claims, statuses: review.statuses,
                                      transactions: review.transactions) {
            try await wallet.submitPresentation(review)
        }
    }

    func signingIdentityManager() async throws -> SigningIdentityManager? { try await wallet().signingIdentity }

    func bootstrap(signingProtection: WalletDemoSigningProtection) async throws -> WalletDemoBootstrapResult {
        let service = try await wallet().signingIdentity
        guard case .active(let identity) = try await service.state() else {
            throw WalletError.invalidInput("Select a signing identity before opening the wallet")
        }
        return WalletDemoBootstrapResult(keyID: identity.keyID, did: identity.did,
            publicJWK: identity.publicJWK, keyUseAuthorizationPolicy: identity.authorization)
    }

    func signingProtectionAvailability(
        _ signingProtection: WalletDemoSigningProtection
    ) async throws -> WalletDemoSigningProtectionAvailability {
        switch try await wallet().keyUseAuthorizationPreflight(policy: .explicit(signingProtection.authorizationPolicy)) {
        case .supported: .available
        case .unsupported(.biometricNotEnrolled): .biometricNotEnrolled
        case .unsupported(.deviceCredentialNotSet): .deviceCredentialNotSet
        case .unsupported(.biometricUnavailable): .biometricUnavailable
        case .unsupported(.unsupportedCombination): .unsupported
        }
    }

    func credentialStatusUpdates() async throws -> AsyncThrowingStream<CredentialStatusSnapshot, Error> { try await wallet().credentialStatuses }

    func reconcileBackgroundStatus(automaticChecks: Bool, resumePaused: Bool) async throws -> CredentialStatusMaintenanceEnrollment? {
        try await cachedWallet?.reconcileCredentialStatusMaintenance(automaticChecks: automaticChecks, resumePaused: resumePaused)
    }

    func setBackgroundStatusPreference(_ preference: CredentialStatusMaintenancePreference) async throws -> CredentialStatusMaintenanceEnrollment? {
        try await cachedWallet?.setCredentialStatusMaintenance(preference)
    }

    func invalidateCredentialStatusSnapshot() async throws {
        try await cachedWallet?.invalidateCredentialStatusSnapshot()
    }

    func acknowledgeCredentialStatusNotice(credentialID: String, version: String) async throws {
        try await cachedWallet?.acknowledgeCredentialStatusNotice(credentialID: credentialID, version: version)
    }

    func credentialStatusSnapshot() async throws -> CredentialStatusSnapshot? { try await wallet().credentialStatusSnapshot() }
    func refreshCredentialStatuses(ids: [String]?, force: Bool) async throws -> [CredentialStatusRefreshResult] { try await wallet().refreshCredentialStatuses(ids: ids, force: force) }

    func credentialSummaries() async throws -> [CredentialSummary] { try await wallet().credentialSummaries() }
    func credential(id: String) async throws -> Credential? { try await wallet().credential(id: id) }

    func listDeferredIssuance() async throws -> [DeferredCredential] { try await wallet().listDeferredIssuance() }
    func deliveryResults(_ sessionID: IssuanceSessionID) async throws -> [DeliveryResult] {
        try await wallet().recentIssuanceResults(sessionID: sessionID).compactMap { receipt in
            guard let id = receipt.deliveryID else { return nil }
            return DeliveryResult(id: id, saved: receipt.storedCredentialIDs, complete: receipt.status == .stored)
        }
    }
    func issuanceReviewState(sessionID: IssuanceSessionID) async throws -> IssuanceReviewState {
        try await wallet().issuanceReviewState(sessionID: sessionID)
    }
    func startIssuance(_ request: IssuanceRequest) async throws -> ReviewedIssuanceOffer {
        let session = try await wallet().startIssuance(request)
        return .init(id: session.id, offer: session.offer)
    }
    private func reviewedSession(_ sessionID: IssuanceSessionID) async throws -> IssuanceSession? {
        do {
            return try await wallet().resumeIssuance(sessionID)
        } catch WalletError.storage(let detail) {
            throw ReviewedOfferReadFailure(failure: .storage(detail))
        }
    }

    func beginAuthorizationIssuance(sessionID: IssuanceSessionID, credentials: [IssuanceCredentialSelection]?) async throws -> BrowserIssuanceRequest {
        let registration = IssuanceClientRegistration(clientID: "eudiw-abca", redirectURI: URL(string: "openid://")!)
        guard case .authorizationCode(let offer) = try await reviewedSession(sessionID)?.grant else {
            throw ReviewedOfferUnavailable()
        }
        let pending = try await offer.beginAuthorization(using: registration, credentials: credentials)
        return .init(id: pending.id, request: pending.request)
    }

    func continuePreAuthorizedIssuance(sessionID: IssuanceSessionID, transactionCode: String?, credentials: [IssuanceCredentialSelection]?) async throws -> IssuanceOutcome {
        guard case .preAuthorized(let offer) = try await reviewedSession(sessionID)?.grant else {
            throw ReviewedOfferUnavailable()
        }
        return try await offer.accept(transactionCode: transactionCode, credentials: credentials,
                                      clientID: offer.requiresClientID(credentials: credentials) ? "eudiw-abca" : nil)
    }

    func completeAuthorization(_ authorizationID: IssuanceAuthorizationID, callback: URL) async throws -> IssuanceOutcome {
        try await wallet().completeAuthorization(authorizationID, callback: callback)
    }

    func pendingReview(_ id: IssuanceSessionID, retry: IssuanceRetry) async throws -> RestoredIssuanceReview? {
        if retry == .offer {
            guard let session = try await wallet().resumeIssuance(id),
                  let accepted = session.acceptedCredentials else { return nil }
            var counts = Dictionary(uniqueKeysWithValues: session.offer.credentials.map { ($0.configurationID, 0) })
            for selection in accepted {
                switch selection.holders {
                case .existing(let bindings): counts[selection.configurationID] = bindings.count
                case .newKeys(let count): counts[selection.configurationID] = count
                }
            }
            return RestoredIssuanceReview(offer: session.offer, copyCounts: counts)
        }
        guard let review = try await wallet().pendingIssuanceSigning(id) else { return nil }
        return RestoredIssuanceReview(
            offer: review.offer,
            copyCounts: Dictionary(review.remaining.map { ($0.target.configurationID, $0.copies) }, uniquingKeysWith: max)
        )
    }
    func approveSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome { try await wallet().retryIssuanceSigning(sessionID: sessionID) }
    func declineSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome { try await wallet().declineIssuanceSigning(sessionID: sessionID) }
    func cancelIssuance(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome {
        try await wallet().cancelIssuance(sessionID: sessionID)
    }

    func resumeDeferredIssuance(_ id: DeferredIssuanceID) async throws -> IssuanceOutcome { try await wallet().resumeDeferredIssuance(id) }

    func previewPresentation(request: URL) async throws -> PresentationPreviewResult {
        try await wallet().previewPresentation(request: request)
    }

    func rejectPresentation(previewHandle: PresentationPreviewHandle) async throws -> PresentationResult {
        try await wallet().rejectPresentation(previewHandle: previewHandle)
    }

    func discardPresentationPreview(_ previewHandle: PresentationPreviewHandle) async throws {
        try await wallet().discardPresentationPreview(previewHandle)
    }

    func deleteCredential(id: String) async throws -> Bool {
        try await wallet().deleteCredential(id: id)
    }

    func deleteLocalData() async throws {
        let opened = try await wallet()
        try await opened.deleteLocalData()
        if cachedWallet === opened { cachedWallet = nil }
    }

    private let configuration: Result<WalletConfiguration, Error>
    private var cachedWallet: Wallet?
    private var opening: Task<Wallet, Error>?

    func migrationWallet() async throws -> Wallet { try await wallet() }

    private func wallet() async throws -> Wallet {
        if let cachedWallet {
            return cachedWallet
        }

        if let opening { return try await opening.value }
        let task = Task {
            defer { opening = nil }
            let opened = try await Wallet(configuration: configuration.get())
            cachedWallet = opened
            return opened
        }
        opening = task
        return try await task.value
    }
}

@MainActor
extension SDKWalletClient: ProximityWalletClient {
    func proximityPresentationCapabilities(
        configuration: ProximityConfiguration
    ) async throws -> ProximityCapabilities {
        try await wallet().proximityPresentationCapabilities(configuration: configuration)
    }

    func startProximityPresentation(
        configuration: ProximityConfiguration
    ) async throws -> any DemoProximityPresentationSession {
        try await wallet().startProximityPresentation(configuration: configuration)
    }
}

/// Result of bootstrapping wallet key material and DID state.
struct WalletDemoBootstrapResult: Equatable, Sendable {
    /// Identifier of the created or selected wallet key.
    let keyID: String

    /// Optional DID associated with the wallet.
    let did: String?

    /// Public JWK of ``keyID`` as a JSON object string. Private material is never included.
    let publicJWK: String

    /// Immutable authorization policy of the persisted signing key.
    let keyUseAuthorizationPolicy: WalletKeyUseAuthorizationPolicy

    /// Creates a bootstrap result.
    ///
    /// - Parameters:
    ///   - keyID: Identifier of the created or selected wallet key.
    ///   - did: Optional DID associated with the wallet.
    ///   - publicJWK: Public JWK of the wallet key as a JSON object string.
    ///   - keyUseAuthorizationPolicy: Authorization required for private-key use.
    init(
        keyID: String,
        did: String?,
        publicJWK: String,
        keyUseAuthorizationPolicy: WalletKeyUseAuthorizationPolicy
    ) {
        self.keyID = keyID
        self.did = did
        self.publicJWK = publicJWK
        self.keyUseAuthorizationPolicy = keyUseAuthorizationPolicy
    }
}
