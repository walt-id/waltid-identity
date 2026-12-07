import Foundation
import WalletDemoIdentityDocumentSupport
import WalletDemoSharingUI
@testable import WalletSDK
import XCTest

/// Stub the system-owned request context to exercise both stages of provider consent.
final class AnnexCPresentationModelTests: XCTestCase {

    @MainActor
    func testTheProviderReviewOpensWithOneCredentialChosenForEachRequestedDocument() async {
        let model = makeModel(
            context: StubRequestContext(),
            makeWallet: { StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"])) }
        )

        await model.prepare()

        XCTAssertNil(model.failure)
        let review = model.review
        XCTAssertNotNil(review, "A prepared request must produce a review rather than an empty screen")
        XCTAssertEqual(review?.request.requester?.verifiedOrigin, "https://reader.example")
        XCTAssertEqual(model.selection.credentials.map(\.credentialID), ["cred-mdl"])
        XCTAssertTrue(model.hasCompleteSelection, "Share is available once every requested document is answered")
    }

    @MainActor
    func testEveryRequestedDocumentMustBeAnsweredBeforeShareBecomesAvailable() async {
        let model = makeModel(
            context: StubRequestContext(),
            makeWallet: {
                StubWallet(preview: Self.preview(
                    documentTypes: ["org.iso.18013.5.1.mDL", "eu.europa.ec.eudi.pid.1"]
                ))
            }
        )
        await model.prepare()

        XCTAssertEqual(model.selection.credentials.count, 2)
        XCTAssertTrue(model.hasCompleteSelection)

        guard let pid = model.selection.credentials.first(where: { $0.queryID == "annexC.1" }) else {
            return XCTFail("The second requested document was never answered, so the fixture is wrong")
        }
        model.toggleCredential(pid)

        XCTAssertFalse(
            model.hasCompleteSelection,
            "A partial response would answer a different request than the one the reader made"
        )
    }

    @MainActor
    func testDeselectingTheOnlyCredentialWithdrawsShareRatherThanSharingNothing() async {
        let model = makeModel(
            context: StubRequestContext(),
            makeWallet: { StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"])) }
        )
        await model.prepare()
        guard let chosen = model.selection.credentials.first else {
            return XCTFail("The review opened with nothing selected, so there is no deselection to test")
        }

        model.toggleCredential(chosen)

        XCTAssertTrue(model.selection.credentials.isEmpty)
        XCTAssertFalse(model.hasCompleteSelection)
    }

    @MainActor
    func testCancellingTellsThePlatformWithoutAskingForTheRawRequest() async {
        let context = StubRequestContext()
        let model = makeModel(
            context: context,
            makeWallet: { StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"])) }
        )
        await model.prepare()

        model.cancel()

        XCTAssertEqual(context.cancelCount, 1)
        XCTAssertEqual(
            context.sendResponseCount,
            0,
            "Cancelling must not reach the stage that releases the raw request"
        )
    }

    @MainActor
    func testSharingHandsThePlatformTheSealedBytesBuiltFromTheRawRequestAndTheChosenCredentials() async {
        let context = StubRequestContext(rawRequest: Self.rawRequestJSON)
        let wallet = StubWallet(
            preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL", "eu.europa.ec.eudi.pid.1"]),
            responseJSON: #"{"response":"-_--An8"}"#
        )
        let model = makeModel(context: context, makeWallet: { wallet })
        await model.prepare()

        await model.submit()

        XCTAssertNil(model.failure)
        XCTAssertEqual(context.sendResponseCount, 1, "The raw request may be requested exactly once")
        guard let submitted = wallet.submitted else {
            return XCTFail("The platform released the raw request but the wallet was never asked to seal a response")
        }
        // The request ID and origin come from stage 1's retained preview, not from the raw request:
        // that is what binds the sealed response to the request the user actually consented to.
        XCTAssertEqual(submitted.requestID, "request-1")
        XCTAssertEqual(submitted.verifiedOrigin, "https://reader.example")
        XCTAssertEqual(submitted.deviceRequestBase64URL, "ZGV2aWNlLXJlcXVlc3QtYnl0ZXM")
        XCTAssertEqual(submitted.encryptionInfoBase64URL, "ZW5jcnlwdGlvbi1pbmZvLWJ5dGVz")
        XCTAssertEqual(
            submitted.selectedCredentialOptions.map(\.queryID),
            ["annexC.0", "annexC.1"],
            "Documents have to be submitted in the order the request listed them, not in the selection's order"
        )
        XCTAssertEqual(submitted.selectedCredentialOptions.map(\.credentialID), ["cred-mdl", "cred-1"])
        XCTAssertEqual(
            context.sentResponse,
            Data([0xfb, 0xff, 0xbe, 0x02, 0x7f]),
            "Apple gets the decoded sealed bytes, not the wallet's base64url envelope"
        )
    }

    @MainActor
    func testAFailedSealLeavesTheRequestAnsweredNowhereAndTheReviewUsableAgain() async {
        let context = StubRequestContext(rawRequest: Self.rawRequestJSON)
        let wallet = StubWallet(
            preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"]),
            submitFailure: StubWalletFailure()
        )
        let model = makeModel(context: context, makeWallet: { wallet })
        await model.prepare()

        await model.submit()

        XCTAssertEqual(model.directSubmissionFailure, StubWalletFailure().localizedDescription)
        XCTAssertNil(context.sentResponse, "A wallet that could not seal a response must not hand the platform any bytes")
        XCTAssertFalse(
            model.isSubmitting,
            "Staying in the submitting state would leave the user with a spinner and no way to retry or cancel"
        )
    }

    @MainActor
    func testProviderSubmitsTheCapturedStatusRevisionWithoutUsingTheOrdinaryPath() async throws {
        let status = try WalletVisualFixtures().credentialStatus("revoked_current")
        let snapshot = CredentialStatusSnapshot(evaluatedAt: Date(), credentials: [
            CredentialStatusRecord(credentialID: "cred-mdl", storeIndex: 0, value: status),
        ], refreshingCredentialIDs: [])
        let context = StubRequestContext(rawRequest: Self.rawRequestJSON)
        let wallet = StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"]),
            responseJSON: #"{"response":"-_--An8"}"#, statusSnapshot: snapshot)
        let model = makeModel(context: context, makeWallet: { wallet })
        await model.prepare()
        XCTAssertEqual(model.credentialStatusReadState, .available)
        XCTAssertEqual(model.credentialStatuses["cred-mdl"], status)
        let revisions = ["cred-mdl": status.presentation.advisoryRevision]

        await model.submit(reviewedStatus: revisions)

        XCTAssertNil(model.failure)
        XCTAssertEqual(wallet.reviewedStatus, revisions)
        XCTAssertEqual(wallet.ordinarySubmissions, 0, "The provider must not discard the reviewed binding")
        XCTAssertEqual(wallet.submitted?.selectedCredentialOptions.map(\.credentialID), ["cred-mdl"])
        XCTAssertEqual(context.sentResponse, Data([0xfb, 0xff, 0xbe, 0x02, 0x7f]))
        XCTAssertEqual(wallet.closed, 1)
    }

    @MainActor
    func testOneTapSharesThePickedCredentialWithoutConsultingItsCachedStatus() async throws {
        let status = try WalletVisualFixtures().credentialStatus("revoked_current")
        let snapshot = CredentialStatusSnapshot(evaluatedAt: Date(), credentials: [
            CredentialStatusRecord(credentialID: "cred-mdl", storeIndex: 0, value: status),
        ], refreshingCredentialIDs: [])
        let context = StubRequestContext(rawRequest: Self.rawRequestJSON)
        let wallet = StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"]),
            responseJSON: #"{"response":"-_--An8"}"#, statusSnapshot: snapshot)
        let model = makeModel(context: context, makeWallet: { wallet })

        await model.prepare(reviewStatus: false)
        await model.submit()

        XCTAssertEqual(wallet.statusReadCount, 0)
        XCTAssertEqual(wallet.statusSubscriptionCount, 0)
        XCTAssertNil(wallet.reviewedStatus)
        XCTAssertEqual(wallet.ordinarySubmissions, 1)
        XCTAssertEqual(context.sentResponse, Data([0xfb, 0xff, 0xbe, 0x02, 0x7f]))
    }

    @MainActor
    func testOneTapFailureOpensAStatusReviewAndWaitsForExplicitRetry() async throws {
        let status = try WalletVisualFixtures().credentialStatus("revoked_current")
        let snapshot = CredentialStatusSnapshot(evaluatedAt: Date(), credentials: [
            CredentialStatusRecord(credentialID: "cred-mdl", storeIndex: 0, value: status),
        ], refreshingCredentialIDs: [])
        let context = StubRequestContext(rawRequest: Self.rawRequestJSON)
        let wallet = StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"]),
            responseJSON: #"{"response":"-_--An8"}"#, statusSnapshot: snapshot,
            directSubmitFailure: StubWalletFailure())
        let model = makeModel(context: context, makeWallet: { wallet })

        await model.prepare(reviewStatus: false)
        XCTAssertEqual(wallet.statusReadCount, 0)
        await model.submit()

        XCTAssertFalse(model.isSubmitting)
        XCTAssertNil(model.failure)
        XCTAssertEqual(model.directSubmissionFailure, StubWalletFailure().localizedDescription)
        XCTAssertNil(context.sentResponse)
        XCTAssertEqual(context.sendResponseCount, 1)
        XCTAssertEqual(wallet.statusReadCount, 1)
        let review = try XCTUnwrap(model.review)
        let ui = model.credentialStatusUIContext
        let selected = ui.selectedStatuses(review: review, selection: model.selection)
        let revisions = try XCTUnwrap(ui.reviewedRevisions(for: selected))
        XCTAssertEqual(revisions, ["cred-mdl": status.presentation.advisoryRevision])

        await model.submit(reviewedStatus: revisions)
        XCTAssertEqual(context.sendResponseCount, 2)
        XCTAssertEqual(wallet.ordinarySubmissions, 1)
        XCTAssertEqual(wallet.reviewedStatus, revisions)
        XCTAssertEqual(context.sentResponse, Data([0xfb, 0xff, 0xbe, 0x02, 0x7f]))
        XCTAssertEqual(wallet.closed, 1)
    }

    @MainActor
    func testCancellingAFailedOneTapAttemptStopsThePendingStatusReview() async {
        let started = expectation(description: "Loading the recovery review")
        let gate = PreparationGate(started: started)
        let context = StubRequestContext(rawRequest: Self.rawRequestJSON)
        let wallet = StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"]),
            directSubmitFailure: StubWalletFailure(), statusReadGate: gate)
        let model = makeModel(context: context, makeWallet: { wallet })
        await model.prepare(reviewStatus: false)
        let direct = Task { await model.submit() }
        await fulfillment(of: [started], timeout: 5)

        model.cancel()
        await gate.release()
        await direct.value

        XCTAssertEqual(context.cancelCount, 1)
        XCTAssertEqual(context.sendResponseCount, 1)
        XCTAssertNil(context.sentResponse)
        XCTAssertEqual(wallet.statusSubscriptionCount, 0)
    }

    @MainActor
    func testStatusChangeWithAnUnreadableRereadReturnsTheProviderToReviewWithoutSealing() async throws {
        let status = try WalletVisualFixtures().credentialStatus("revoked_current")
        let snapshot = CredentialStatusSnapshot(evaluatedAt: Date(), credentials: [
            CredentialStatusRecord(credentialID: "cred-mdl", storeIndex: 0, value: status),
        ], refreshingCredentialIDs: [])
        let context = StubRequestContext(rawRequest: Self.rawRequestJSON)
        let wallet = StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"]),
            submitFailure: WalletError.credentialStatusReviewChanged,
            statusSnapshot: snapshot, failStatusReread: true)
        let model = makeModel(context: context, makeWallet: { wallet })
        await model.prepare()

        await model.submit(reviewedStatus: ["cred-mdl": status.presentation.advisoryRevision])

        XCTAssertFalse(model.isSubmitting)
        XCTAssertTrue(model.hasCompleteSelection)
        XCTAssertEqual(model.credentialStatusReadState, .unavailable)
        XCTAssertEqual(model.credentialStatuses["cred-mdl"], status, "A failed local read retains earlier evidence")
        XCTAssertEqual(model.statusReviewNotice, "Status changed, but its latest details are unavailable. Try again.")
        XCTAssertNil(context.sentResponse)
        XCTAssertEqual(wallet.ordinarySubmissions, 0)
        model.cancel()
        XCTAssertEqual(context.cancelCount, 1, "The recovered review must remain dismissible")
    }

    @MainActor
    func testAMissingVerifiedOriginFailsTheRequestRatherThanReviewingAnAnonymousCaller() async {
        let model = makeModel(
            context: StubRequestContext(verifiedOrigin: nil),
            makeWallet: { StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"])) }
        )

        await model.prepare()

        XCTAssertNotNil(model.failure)
        XCTAssertNil(model.review, "There is nothing safe to review when the wallet cannot bind a response to an origin")
    }

    @MainActor
    func testCancellationDuringPreparationCannotRestoreAReviewOrAutoSubmit() async {
        for (pauseAtPreview, cancelTask) in [(false, false), (false, true), (true, false)] {
            let started = expectation(description: "Preparation suspended")
            let gate = PreparationGate(started: started)
            let context = StubRequestContext()
            let wallet = StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"]),
                                    previewGate: pauseAtPreview ? gate : nil)
            let model = makeModel(context: context, makeWallet: {
                if !pauseAtPreview { await gate.wait() }
                return wallet
            })
            let preparation = Task { await model.prepare() }
            await fulfillment(of: [started], timeout: 5)
            await model.prepare() // A repeated SwiftUI task must not open a second request.
            if cancelTask { preparation.cancel() }
            else { model.cancel(); model.cancel() }
            await gate.release()
            await preparation.value
            await model.submit() // The preview-off path also cannot release a cancelled request.
            XCTAssertNil(model.review)
            XCTAssertNil(model.failure)
            XCTAssertEqual(context.cancelCount, 1)
            XCTAssertEqual(context.sendResponseCount, 0)
            let closed = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in wallet.closed == 1 }, object: nil)
            let closure = await XCTWaiter.fulfillment(of: [closed], timeout: 5)
            XCTAssertEqual(closure, .completed, "Cancellation must close even a wallet opened after the request ended")
        }
    }

    @MainActor
    func testProviderUsesOnlyEntitledActiveEntriesAndRechecksTheAccountBeforeSigning() async {
        let document = DesiredIdentityDocumentRegistration(documentIdentifier: "allowed", documentType: "org.iso.18013.5.1.mDL")
        let unsupported = DesiredIdentityDocumentRegistration(documentIdentifier: "hidden", documentType: "other")
        let state = Projection(.published(walletID: "active", registrations: [document, unsupported]))
        let wallet = StubWallet(preview: Self.preview(documentTypes: [document.documentType]), responseJSON: #"{"response":"AQ"}"#)
        let context = StubRequestContext(rawRequest: Self.rawRequestJSON)
        let model = AnnexCPresentationModel(
            context: context, supportedDocumentTypes: [document.documentType], projection: { state.value },
            makeWallet: { id in
                XCTAssertEqual(id, "active")
                return wallet
            }
        )
        await model.prepare()
        XCTAssertEqual(wallet.previewIDs, ["allowed"])
        state.value = .published(walletID: "other", registrations: [document])
        await model.submit()
        XCTAssertNotNil(model.failure)
        XCTAssertEqual(wallet.ordinarySubmissions, 0)
        XCTAssertNil(context.sentResponse)
    }

    @MainActor
    func testNoUsableProjectionNeverOpensTheWholeWallet() async {
        for projection: DesiredRegistrationProjection in [
            .missing, .malformed(reason: "corrupt"), .published(walletID: "active", registrations: []),
            .published(walletID: "active", registrations: [.init(documentIdentifier: "hidden", documentType: "other")])
        ] {
            let model = AnnexCPresentationModel(
                context: StubRequestContext(), supportedDocumentTypes: IdentityDocumentNamespace.demoDocumentTypes,
                projection: { projection }, makeWallet: { _ in XCTFail("No eligible document"); throw StubWalletFailure() }
            )
            await model.prepare()
            XCTAssertNil(model.review)
            XCTAssertNotNil(model.failure)
        }
    }

    @MainActor
    func testEncodingAndDeliveryFailureCannotResubmitASealedResponse() async {
        for deliveredToApple in [false, true] {
            let context = StubRequestContext(rawRequest: Self.rawRequestJSON, failAfterBuild: true)
            let wallet = StubWallet(preview: Self.preview(documentTypes: ["org.iso.18013.5.1.mDL"]),
                                    responseJSON: deliveredToApple ? #"{"response":"AQ"}"# : "{}")
            let model = makeModel(context: context, makeWallet: { wallet })
            await model.prepare()
            await model.submit()
            await model.submit(reviewedStatus: [:])
            XCTAssertNotNil(model.failure)
            XCTAssertEqual(model.failure?.contains("uncertain"), deliveredToApple)
            XCTAssertEqual(context.sentResponse, deliveredToApple ? Data([1]) : nil)
            XCTAssertEqual(context.sendResponseCount, 1)
            XCTAssertEqual(wallet.ordinarySubmissions, 1)
            XCTAssertNil(wallet.reviewedStatus)
            XCTAssertEqual(wallet.closed, 1)
            model.cancel()
            XCTAssertEqual(context.cancelCount, 1)
        }
    }

    // MARK: - Stubs

    private final class Projection: @unchecked Sendable {
        private let lock = NSLock()
        private var stored: DesiredRegistrationProjection
        init(_ value: DesiredRegistrationProjection) { stored = value }
        var value: DesiredRegistrationProjection {
            get { lock.withLock { stored } }
            set { lock.withLock { stored = newValue } }
        }
    }

    private func makeModel(
        context: any AnnexCRequestContext,
        makeWallet: @escaping @Sendable () async throws -> any AnnexCPresentationWallet
    ) -> AnnexCPresentationModel {
        AnnexCPresentationModel(
            context: context, supportedDocumentTypes: IdentityDocumentNamespace.demoDocumentTypes,
            projection: { .published(walletID: "active", registrations: [
                .init(documentIdentifier: "allowed", documentType: "org.iso.18013.5.1.mDL")
            ]) },
            makeWallet: { _ in try await makeWallet() }
        )
    }

    /// Stands in for Apple's context, and for the platform's half of the two-stage flow.
    ///
    /// ``sendResponse(_:)`` runs the closure with `rawRequest` and keeps what it returned: the wallet only
    /// sees the `DeviceRequest` and `EncryptionInfo` inside that closure, so counting calls alone would
    /// leave the path from released request to sealed bytes unexercised.
    private final class StubRequestContext: AnnexCRequestContext, @unchecked Sendable {
        private let origin: URL?
        private let rawRequest: Data?
        private let failAfterBuild: Bool
        private let lock = NSLock()
        private var counts = (cancel: 0, sendResponse: 0)
        private var response: Data?

        var cancelCount: Int { lock.withLock { counts.cancel } }
        var sendResponseCount: Int { lock.withLock { counts.sendResponse } }
        /// Bytes the model handed back, or `nil` if it never produced any.
        var sentResponse: Data? { lock.withLock { response } }

        init(verifiedOrigin: URL? = URL(string: "https://reader.example"), rawRequest: Data? = nil, failAfterBuild: Bool = false) {
            self.failAfterBuild = failAfterBuild
            origin = verifiedOrigin
            self.rawRequest = rawRequest
        }

        func parsedRequest() -> AnnexCParsedRequest {
            AnnexCParsedRequest(documents: [
                AnnexCDocumentRequest(
                    documentType: "org.iso.18013.5.1.mDL",
                    intentToRetain: ["org.iso.18013.5.1": ["family_name": false]],
                    mandatory: true
                ),
            ], readerCertificateChains: [])
        }

        var verifiedOrigin: URL? { origin }

        func cancelRequest() {
            lock.withLock { counts.cancel += 1 }
        }

        // Annotated explicitly because this target compiles with approachable concurrency while the
        // support package does not, so the inferred isolation of the closure would not match.
        func sendResponse(
            _ build: @escaping @Sendable @concurrent (RawAnnexCRequest) async throws -> Data
        ) async throws {
            lock.withLock { counts.sendResponse += 1 }
            guard let rawRequest else { return }
            let sealed = try await build(RawAnnexCRequest(data: rawRequest))
            lock.withLock { response = sealed }
            if failAfterBuild { throw CancellationError() }
        }
    }

    /// The wallet's failure, distinguishable in an assertion from any error the orchestration invents.
    private struct StubWalletFailure: LocalizedError {
        var errorDescription: String? { "Stub wallet refused to seal a response" }
    }

    /// Everything the wallet was asked to seal, kept so stage 2's arguments can be asserted exactly.
    private struct SubmittedPresentation: Sendable {
        let requestID: String
        let verifiedOrigin: String
        let deviceRequestBase64URL: String
        let encryptionInfoBase64URL: String
        let selectedCredentialOptions: [PresentationCredentialSelection]
    }

    private final class StubWallet: AnnexCPresentationWallet, @unchecked Sendable {
        private let preview: AnnexCPresentationPreview
        private let responseJSON: String
        private let submitFailure: (any Error)?
        private let directSubmitFailure: (any Error)?
        private let previewGate: PreparationGate?
        private let statusReadGate: PreparationGate?
        private let statusSnapshot: CredentialStatusSnapshot?
        private let failStatusReread: Bool
        private let lock = NSLock()
        private var selectedIDs = [String]()
        var previewIDs: [String] { lock.withLock { selectedIDs } }
        private var recorded: SubmittedPresentation?
        private var recordedStatus: [String: String]?
        private var statusReads = 0
        private var statusSubscriptions = 0
        private var ordinaryCount = 0
        private var closeCount = 0

        /// Stage 2's arguments, or `nil` if the wallet was never asked to seal anything.
        var submitted: SubmittedPresentation? { lock.withLock { recorded } }
        var reviewedStatus: [String: String]? { lock.withLock { recordedStatus } }
        var ordinarySubmissions: Int { lock.withLock { ordinaryCount } }
        var closed: Int { lock.withLock { closeCount } }
        var statusReadCount: Int { lock.withLock { statusReads } }
        var statusSubscriptionCount: Int { lock.withLock { statusSubscriptions } }

        init(
            preview: AnnexCPresentationPreview,
            responseJSON: String = "{}",
            submitFailure: (any Error)? = nil,
            previewGate: PreparationGate? = nil,
            statusSnapshot: CredentialStatusSnapshot? = nil,
            failStatusReread: Bool = false,
            directSubmitFailure: (any Error)? = nil,
            statusReadGate: PreparationGate? = nil
        ) {
            self.preview = preview
            self.responseJSON = responseJSON
            self.submitFailure = submitFailure
            self.directSubmitFailure = directSubmitFailure
            self.previewGate = previewGate
            self.statusReadGate = statusReadGate
            self.statusSnapshot = statusSnapshot
            self.failStatusReread = failStatusReread
        }

        func cachedCredentialStatuses() async throws -> CredentialStatusSnapshot? {
            await statusReadGate?.wait()
            let shouldFail = lock.withLock { statusReads += 1; return failStatusReread && statusReads > 1 }
            if shouldFail { throw StubWalletFailure() }
            return statusSnapshot
        }

        func cachedCredentialStatusUpdates() async throws -> AsyncThrowingStream<CredentialStatusSnapshot, Error> {
            lock.withLock { statusSubscriptions += 1 }
            return AsyncThrowingStream { $0.finish() }
        }

        func closeStatusWallet() async throws { lock.withLock { closeCount += 1 } }

        func previewAnnexCPresentation(
            parsedRequest: AnnexCParsedRequest,
            verifiedOrigin: String,
            selectedRegistryEntryIDs: [String]
        ) async throws -> AnnexCPresentationPreview {
            lock.withLock { selectedIDs = selectedRegistryEntryIDs }
            await previewGate?.wait()
            return preview
        }

        func submitAnnexCPresentation(_ submission: AnnexCSubmission) async throws -> DigitalCredentialResponse {
            lock.withLock { ordinaryCount += 1 }
            if let directSubmitFailure { throw directSubmitFailure }
            return try seal(requestID: submission.requestID, verifiedOrigin: submission.verifiedOrigin,
                deviceRequestBase64URL: submission.deviceRequestBase64URL, encryptionInfoBase64URL: submission.encryptionInfoBase64URL,
                selectedCredentialOptions: submission.selectedCredentialOptions)
        }

        func submitStatusReviewedAnnexCPresentation(_ submission: AnnexCSubmission, reviewedStatus: [String: String]) async throws -> DigitalCredentialResponse {
            lock.withLock { recordedStatus = reviewedStatus }
            return try seal(requestID: submission.requestID, verifiedOrigin: submission.verifiedOrigin,
                deviceRequestBase64URL: submission.deviceRequestBase64URL, encryptionInfoBase64URL: submission.encryptionInfoBase64URL,
                selectedCredentialOptions: submission.selectedCredentialOptions)
        }

        private func seal(requestID: String, verifiedOrigin: String, deviceRequestBase64URL: String,
            encryptionInfoBase64URL: String, selectedCredentialOptions: [PresentationCredentialSelection]) throws -> DigitalCredentialResponse {
            lock.withLock {
                recorded = SubmittedPresentation(
                    requestID: requestID,
                    verifiedOrigin: verifiedOrigin,
                    deviceRequestBase64URL: deviceRequestBase64URL,
                    encryptionInfoBase64URL: encryptionInfoBase64URL,
                    selectedCredentialOptions: selectedCredentialOptions
                )
            }
            if let submitFailure { throw submitFailure }
            return DigitalCredentialResponse(protocolIdentifier: "org-iso-mdoc", dataJSON: responseJSON)
        }
    }

    /// What the platform releases after consent: base64url `DeviceRequest` and `DCAPIEncryptionInfo`.
    private static let rawRequestJSON = Data(#"""
    {
      "deviceRequest": "ZGV2aWNlLXJlcXVlc3QtYnl0ZXM",
      "encryptionInfo": "ZW5jcnlwdGlvbi1pbmZvLWJ5dGVz"
    }
    """#.utf8)

    private static func preview(
        documentTypes: [String],
        credentialOptions: [PresentationCredentialOption]? = nil
    ) -> AnnexCPresentationPreview {
        AnnexCPresentationPreview(
            requestID: "request-1",
            verifiedOrigin: "https://reader.example",
            parsedRequest: AnnexCParsedRequest(
                documents: documentTypes.map {
                    AnnexCDocumentRequest(documentType: $0, intentToRetain: ["org.iso.18013.5.1": ["family_name": false]], mandatory: true)
                },
                readerCertificateChains: []
            ),
            credentialOptions: credentialOptions ?? documentTypes.enumerated().map { index, _ in
                option(queryID: "annexC.\(index)", credentialID: index == 0 ? "cred-mdl" : "cred-\(index)")
            },
            credentialRequirements: documentTypes.indices.map { index in
                try! PresentationCredentialRequirement(options: [["annexC.\(index)"]])
            },
            readerTrust: .pendingRawRequest
        )
    }

    private static func option(queryID: String, credentialID: String) -> PresentationCredentialOption {
        try! PresentationCredentialOption(
            queryID: queryID, credential: .init(id: credentialID, format: "mso_mdoc", issuer: "https://issuer.example", subject: "did:example:holder", label: "Mobile Driving Licence"),
            disclosures: [
                PresentationDisclosure(
                    path: #"["org.iso.18013.5.1","family_name"]"#,
                    valueJSON: "\"Doe\"",
                    disposition: .requiredSelective,
                    name: "family_name",
                    displayValue: "Doe",
                    intentToRetain: false
                ),
            ]
        )
    }
}

private actor PreparationGate {
    private let started: XCTestExpectation
    private var continuation: CheckedContinuation<Void, Never>?
    private var released = false

    init(started: XCTestExpectation) { self.started = started }
    func wait() async {
        started.fulfill()
        if released { return }
        await withCheckedContinuation { continuation = $0 }
    }
    func release() {
        released = true
        continuation?.resume()
        continuation = nil
    }
}
