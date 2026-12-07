import Foundation
import OSLog
import WalletDemoSharingUI
import WalletSDK

/// Wallet operations the Annex C two-stage flow needs.
///
/// A protocol rather than a concrete `Wallet` so the orchestration below - which is where the
/// selection and staging rules live - can be exercised without a database, a Keychain, or a device.
public protocol AnnexCPresentationWallet: Sendable {
    func cachedCredentialStatuses() async throws -> CredentialStatusSnapshot?
    func cachedCredentialStatusUpdates() async throws -> AsyncThrowingStream<CredentialStatusSnapshot, Error>
    func closeStatusWallet() async throws
    func submitStatusReviewedAnnexCPresentation(_ submission: AnnexCSubmission, reviewedStatus: [String: String]) async throws -> DigitalCredentialResponse

    /// Stage 1: retain the pre-consent request and report what could satisfy it.
    func previewAnnexCPresentation(
        parsedRequest: AnnexCParsedRequest,
        verifiedOrigin: String,
        selectedRegistryEntryIDs: [String]
    ) async throws -> AnnexCPresentationPreview

    /// Stage 2: match the raw request against the retained preview and seal the response.
    func submitAnnexCPresentation(_ submission: AnnexCSubmission) async throws -> DigitalCredentialResponse
}

public extension AnnexCPresentationWallet {
    func cachedCredentialStatuses() async throws -> CredentialStatusSnapshot? { nil }
    func cachedCredentialStatusUpdates() async throws -> AsyncThrowingStream<CredentialStatusSnapshot, Error> { AsyncThrowingStream { $0.finish() } }
    func closeStatusWallet() async throws {}

}
extension Wallet: AnnexCPresentationWallet {
    public func cachedCredentialStatuses() async throws -> CredentialStatusSnapshot? { try await credentialStatusSnapshot() }
    public func cachedCredentialStatusUpdates() async throws -> AsyncThrowingStream<CredentialStatusSnapshot, Error> { credentialStatuses }
    public func closeStatusWallet() async throws { try await close() }
}

/// Drives one Annex C presentation from Apple's request to the sealed response.
///
/// Both demos share this so that consent, selection, and the two-stage submission behave identically;
/// only the SwiftUI around it differs. `@MainActor` because it is the state backing a view.
@MainActor
public final class AnnexCPresentationModel: ObservableObject {
    /// Consent state once the wallet has evaluated the request; `nil` while preparing.
    @Published public private(set) var preview: AnnexCPresentationPreview?
    /// User-facing failure text, if the flow cannot continue.
    @Published public private(set) var failure: String?
    /// A failed direct response keeps this request in explicit wallet review.
    @Published public private(set) var directSubmissionFailure: String?
    /// Locks interaction once a response is being sealed or the platform request has ended.
    public var isSubmitting: Bool { phase == .submitting || phase == .signing || phase == .sealed || phase == .returning }
    /// What the user is being asked to share, in the wallet's shared review vocabulary.
    ///
    /// Derived from ``preview`` so the review UI never sees the Annex C preview handle, the retained
    /// request ID or the platform request context - those stay here, with the orchestration that has
    /// to submit them.
    @Published public private(set) var credentialStatuses: [String: CredentialStatus] = [:]
    @Published public private(set) var credentialStatusReadState = CredentialStatusReadState.loading
    public var credentialStatusAvailable: Bool { credentialStatusReadState == .available }
    private var credentialStatusStoreIndices: [String: Int] = [:]
    public var credentialStatusUIContext: CredentialStatusUIContext {
        CredentialStatusUIContext(values: credentialStatuses, storeIndices: credentialStatusStoreIndices,
            readState: credentialStatusReadState, contextKey: ObjectIdentifier(self))
    }
    @Published public private(set) var statusReviewNotice: String?
    private var statusObservation: Task<Void, Never>?

    deinit { statusObservation?.cancel() }
    @Published public private(set) var review: SharingReviewModel?
    /// Credentials and disclosures the user has chosen.
    @Published public private(set) var selection = SharingSelection()

    private let context: any AnnexCRequestContext
    private let readScope: @Sendable () throws -> ProviderDocuments
    private var reviewedScope: ProviderDocuments?
    private let makeWallet: @Sendable (String) async throws -> any AnnexCPresentationWallet
    private let log = Logger(subsystem: "id.walt.wallet.identity-document", category: "presentation")
    private var wallet: (any AnnexCPresentationWallet)?
    private enum Phase { case idle, preparing, reviewing, submitting, signing, sealed, returning, failed, finished }
    @Published private var phase: Phase = .idle

    /// Opens only the wallet named by the current projection. Read it again when Apple releases
    /// the raw request and before returning bytes, since the host can switch wallets during review.
    public nonisolated init(
        context: any AnnexCRequestContext,
        supportedDocumentTypes: Set<String>,
        projection: @escaping @Sendable () -> DesiredRegistrationProjection,
        makeWallet: @escaping @Sendable (String) async throws -> any AnnexCPresentationWallet
    ) {
        self.context = context
        self.readScope = { try ProviderDocuments(projection(), supportedDocumentTypes: supportedDocumentTypes) }
        self.makeWallet = makeWallet
    }

    /// Whether the selection covers all mandatory documents and contains at least one credential.
    public var hasCompleteSelection: Bool {
        review?.hasCompleteCredentialSelection(selection.credentials) == true
    }

    /// Applies a credential toggle using the wallet's shared selection rules.
    public func toggleCredential(_ credential: PresentationCredentialSelection) {
        guard phase == .reviewing, let review else { return }
        selection = review.toggling(credential: credential, in: selection)
    }

    /// Applies a disclosure toggle using the wallet's shared selection rules.
    public func toggleDisclosure(_ disclosure: Set<PresentationDisclosureSelection>) {
        guard phase == .reviewing, let review else { return }
        selection = review.toggling(disclosures: disclosure, in: selection)
    }

    /// Runs stage 1: parses the request, opens the shared wallet, and builds the consent preview.
    public func prepare(reviewStatus: Bool = true) async {
        guard phase == .idle else { return }
        phase = .preparing
        do {
            guard let origin = context.verifiedOrigin else {
                throw IdentityDocumentSupportFailure.missingVerifiedOrigin
            }
            let parsed = try context.parsedRequest()
            let scope = try readScope()
            let wallet = try await makeWallet(scope.walletID)
            guard phase == .preparing, !Task.isCancelled else {
                // Opening may finish after the request or preparation task ended. A fresh,
                // awaited cleanup task can close the wallet even when this task is cancelled.
                _ = await Task { try? await wallet.closeStatusWallet() }.value
                try Task.checkCancellation()
                return
            }
            self.wallet = wallet
            if reviewStatus { try await startStatusReview(wallet) }
            guard phase == .preparing else { await close(wallet); return }
            let prepared = try await wallet.previewAnnexCPresentation(
                parsedRequest: parsed,
                // The platform-asserted origin is passed through verbatim: it is what the wallet must
                // bind the response to, and any normalization here could only make it disagree with
                // what the verifier sees.
                verifiedOrigin: origin.absoluteString,
                selectedRegistryEntryIDs: scope.entries.keys.sorted()
            )
            try Task.checkCancellation()
            guard phase == .preparing else { await close(wallet); return }
            guard try readScope() == scope else { throw IdentityDocumentSupportFailure.documentsChanged }
            reviewedScope = scope
            preview = prepared
            let review = prepared.sharingReview()
            self.review = review
            // The same opening selection every other transport gets, rather than a provider-specific
            // rule: the choice is visible and changeable in the review, and a wallet that pre-selected
            // differently here would answer the same request differently depending on how it was asked.
            selection = SharingSelection(credentials: review.defaultCredentialSelection())
            phase = .reviewing
        } catch is CancellationError {
            cancel()
            if let wallet { await close(wallet) }
        } catch {
            if let wallet { await close(wallet) }
            guard phase != .finished else { return }
            log.error("Annex C preview failed")
            failure = error.localizedDescription
            phase = .reviewing
        }
    }

    private func startStatusReview(_ wallet: any AnnexCPresentationWallet) async throws {
        do {
            let snapshot = try await wallet.cachedCredentialStatuses()
            try Task.checkCancellation()
            guard phase != .finished else { return }
            if let snapshot { installStatuses(snapshot) }
            else { credentialStatusReadState = .unavailable }
        } catch is CancellationError { throw CancellationError() }
        catch {
            try Task.checkCancellation()
            guard phase != .finished else { return }
            credentialStatusReadState = .unavailable
            statusReviewNotice = String(localized: "Credential status is unavailable. Previous results are retained.")
        }
        statusObservation = Task { [weak self] in
            do {
                for try await snapshot in try await wallet.cachedCredentialStatusUpdates() {
                    try Task.checkCancellation()
                    self?.installStatuses(snapshot)
                }
                if !Task.isCancelled, self?.credentialStatusReadState == .loading { self?.credentialStatusReadState = .unavailable }
            } catch is CancellationError {} catch {
                self?.credentialStatusReadState = .unavailable
                self?.statusReviewNotice = String(localized: "Credential status is unavailable. Previous results are retained.")
            }
        }
    }

    /// Runs stage 2: requests the raw request and returns the sealed response to the platform.
    public func submit(reviewedStatus: [String: String]? = nil) async {
        guard phase == .reviewing, let wallet, let preview, let reviewedScope else { return }
        guard reviewedStatus != nil || directSubmissionFailure == nil else { return }
        guard hasCompleteSelection else {
            failure = IdentityDocumentSupportFailure.missingCredentialSelection.localizedDescription
            return
        }
        // Submitted in preview order rather than in the set's order, so the response documents follow
        // the order the request listed them in.
        let selections = preview.credentialOptions
            .map(\.selection)
            .filter(selection.credentials.contains)
        phase = .submitting
        do {
            try await context.sendResponse { [self] rawRequest in
                try await buildResponse(
                    wallet: wallet, scope: reviewedScope, submission: AnnexCSubmission(
                        preview: preview,
                        deviceRequestBase64URL: rawRequest.deviceRequest,
                        encryptionInfoBase64URL: rawRequest.encryptionInfo,
                        selectedCredentialOptions: selections
                    ), reviewedStatus: reviewedStatus
                )
            }
            phase = .finished
            await close(wallet)
        } catch where phase == .sealed || phase == .returning {
            // sendResponse can throw (including cancellation) after accepting the bytes.
            // The SDK consumed the preview as soon as it produced the response.
            failure = phase == .returning
                ? String(localized: "Delivery is uncertain. Check with the requester before starting another request.")
                : String(localized: "The prepared response could not be returned. Start a new request.")
            phase = .failed
            await close(wallet)
        } catch IdentityDocumentSupportFailure.documentsChanged {
            phase = .failed
            failure = IdentityDocumentSupportFailure.documentsChanged.localizedDescription
            await close(wallet)
        } catch WalletError.credentialStatusReviewChanged {
            phase = .reviewing
            guard !Task.isCancelled else { cancel(); return }
            do {
                let snapshot = try await wallet.cachedCredentialStatuses()
                try Task.checkCancellation()
                if let snapshot { installStatuses(snapshot) } else { credentialStatusReadState = .unavailable }
            } catch is CancellationError { cancel(); return }
            catch { credentialStatusReadState = .unavailable }
            guard phase == .reviewing else { return }
            statusReviewNotice = credentialStatusAvailable ? WalletError.credentialStatusReviewChanged.localizedDescription
                : String(localized: "Status changed, but its latest details are unavailable. Try again.")
        } catch is CancellationError {
            phase = .reviewing
            cancel()
        } catch {
            log.error("Annex C response failed")
            phase = .reviewing
            if reviewedStatus == nil {
                directSubmissionFailure = error.localizedDescription
                // A failed direct attempt opens interactive review. Load the evidence that review needs.
                if statusObservation == nil {
                    do { try await startStatusReview(wallet) }
                    catch { cancel() }
                }
            } else {
                failure = error.localizedDescription
            }
        }
    }

    private func buildResponse(
        wallet: any AnnexCPresentationWallet,
        scope: ProviderDocuments,
        submission: AnnexCSubmission,
        reviewedStatus: [String: String]?
    ) async throws -> Data {
        guard phase == .submitting, (try? readScope()) == scope else {
            throw IdentityDocumentSupportFailure.documentsChanged
        }
        phase = .signing
        let response: DigitalCredentialResponse
        if let reviewedStatus {
            response = try await wallet.submitStatusReviewedAnnexCPresentation(submission, reviewedStatus: reviewedStatus)
        } else {
            response = try await wallet.submitAnnexCPresentation(submission)
        }
        phase = .sealed
        let bytes = try encryptedResponseData(fromResponseJSON: response.dataJSON)
        try Task.checkCancellation()
        guard (try? readScope()) == scope else { throw IdentityDocumentSupportFailure.documentsChanged }
        phase = .returning
        return bytes
    }

    private func installStatuses(_ snapshot: CredentialStatusSnapshot) {
        let context = CredentialStatusUIContext(snapshot: snapshot)
        credentialStatuses = context.values
        credentialStatusStoreIndices = context.storeIndices
        credentialStatusReadState = .available
    }

    private func close(_ wallet: any AnnexCPresentationWallet) async {
        let observation = statusObservation
        observation?.cancel()
        self.wallet = nil
        // Await cleanup even when Apple's task has been cancelled.
        await Task {
            await observation?.value
            try? await wallet.closeStatusWallet()
        }.value
    }

    /// Ends the platform request. Closing this dedicated wallet also discards the preview.
    public func cancel() {
        guard !isSubmitting, phase != .finished else { return }
        let preparing = phase == .preparing
        phase = .finished
        statusObservation?.cancel()
        // During preparation the wallet can still be opening or reading. Let prepare drain first.
        if !preparing, let wallet { Task { await close(wallet) } }
        context.cancelRequest()
    }
}
