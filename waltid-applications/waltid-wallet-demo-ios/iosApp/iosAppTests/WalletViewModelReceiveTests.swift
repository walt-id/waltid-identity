import Foundation
import WalletSDK
import WalletDemoSharingUI
import XCTest
@testable import iosApp

@MainActor
final class WalletViewModelReceiveTests: XCTestCase {
    #if DEBUG
    private func holdUntilCancelled(_ gate: MockOperationGate, finished: XCTestExpectation) -> Task<Void, Never> {
        Task {
            defer { finished.fulfill() }
            do {
                try await gate.wait()
                XCTFail("Cancelled mock operation completed successfully")
            } catch {
                XCTAssertTrue(error is CancellationError)
            }
        }
    }

    func testCancellingHeldMockOperationClearsTheControl() async throws {
        let gate = MockOperationGate()
        let finished = expectation(description: "Cancelled operation returned")
        let held = holdUntilCancelled(gate, finished: finished)
        try await waitUntil { gate.isPending }
        held.cancel()
        await fulfillment(of: [finished], timeout: 2)
        XCTAssertFalse(gate.isPending)
    }

    func testCancelledMockOperationCannotReleaseItsReplacement() async throws {
        let gate = MockOperationGate()
        let finished = expectation(description: "First operation returned")
        let first = holdUntilCancelled(gate, finished: finished)
        try await waitUntil { gate.isPending }

        // Queue the replacement before cancellation schedules cleanup on the main actor.
        let replacement = Task { try await gate.wait() }
        first.cancel()
        await fulfillment(of: [finished], timeout: 2)
        try await waitUntil { gate.isPending }
        gate.complete()
        try await replacement.value
        XCTAssertFalse(gate.isPending)
    }
    #endif

    func testDecliningAfterAFailedLookupCancelsTheUnsubmittedOffer() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        model.offerUrl = "openid-credential-offer://issuer.example"
        model.previewOffer()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        await client.failOfferLookup(with: ReviewedOfferReadFailure(failure: .storage("private store diagnostic")))
        model.acceptOffer()
        try await waitUntil { !model.isLoading }
        model.declineOffer()
        try await waitUntilAsync { await client.cancelledIssuanceSessionIDs == ["transaction-code-session"] }
    }

    func testOfferLookupKeepsReviewForStorageFailureAndClosesItWhenUnavailable() async throws {
        let cases: [(IssuanceGrant, any Error)] = [
            (.preAuthorizedCode, ReviewedOfferUnavailable()),
            (.authorizationCode, WalletError.issuanceOutcomeUncertain),
        ]
        for (grant, terminal) in cases {
            let client = TransactionCodeWalletClient(transactionCode: nil, issuanceGrant: grant)
            let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
            model.unlockForTests()
            try await waitUntil { model.isReady }
            model.offerUrl = "openid-credential-offer://issuer.example"
            model.previewOffer()
            try await waitUntil { model.offerPreview != nil && !model.isLoading }

            await client.failOfferLookup(with: ReviewedOfferReadFailure(failure: .storage("private store diagnostic")))
            model.acceptOffer()
            try await waitUntil { !model.isLoading }
            XCTAssertTrue(model.acceptOfferEnabled)
            XCTAssertFalse(model.statusMessage.contains("private store diagnostic"))

            await client.failOfferLookup(with: terminal)
            model.acceptOffer()
            try await waitUntil { !model.isLoading }
            XCTAssertNil(model.offerPreview)
            XCTAssertNil(model.authorizationRequestURL)
            XCTAssertFalse(model.acceptOfferEnabled)
            model.acceptOffer()
            let attempts = await client.receivedIssuanceSelections.count
            XCTAssertEqual(attempts, 2)
        }
    }

    func testIncompleteSavedReceiptRetainsEveryIDAndLocalRefreshCompletesIt() async throws {
        for visible in [Set<String>(), Set(["credential-1"])] {
            let client = TransactionCodeWalletClient(transactionCode: nil, storedCredentialIDs: ["credential-1", "credential-2"])
            await client.setVisibleReceivedIDs(visible)
            let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
            model.unlockForTests()
            try await waitUntil { model.isReady && !model.isLoading }
            model.offerUrl = "openid-credential-offer://issuer.example"
            model.previewOffer()
            try await waitUntil { model.offerPreview != nil && !model.isLoading }
            model.acceptOffer()
            try await waitUntil { !model.isLoading }
            XCTAssertEqual(model.lastReceivedCredentialIDs, ["credential-1", "credential-2"])
            XCTAssertNotNil(model.issuanceReceipt)
            XCTAssertTrue(model.receivedDetailsUnavailable)
            XCTAssertFalse(model.issuanceReceiptComplete)
            XCTAssertFalse(model.receiveCompleted)
            XCTAssertNil(model.offerPreview)
            model.refreshIssuanceStatus()
            try await waitUntil { !model.isLoading }
            XCTAssertFalse(model.issuanceReceiptComplete)
            await client.setVisibleReceivedIDs(["credential-1", "credential-2"])
            model.refreshIssuanceStatus()
            try await waitUntil { !model.isLoading }
            XCTAssertTrue(model.issuanceReceiptComplete)
            XCTAssertTrue(model.receiveCompleted)
            XCTAssertFalse(model.receivedDetailsUnavailable)
            XCTAssertEqual(model.receivedCredentials.map(\.id), ["credential-1", "credential-2"])
            let calls = await client.issuanceContinuationCalls
            XCTAssertEqual(calls, 1)
        }
    }

    func testFailedPostIssuanceReadKeepsReceiptAndLocalRefreshRecovers() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil, storedCredentialIDs: ["credential-1", "credential-2"])
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady && !model.isLoading }
        model.offerUrl = "openid-credential-offer://issuer.example"
        model.previewOffer()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        await client.setUnreadableID("credential-1")
        model.acceptOffer()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.lastReceivedCredentialIDs, ["credential-1", "credential-2"])
        XCTAssertEqual(model.receivedCredentials.map(\.id), ["credential-2"])
        XCTAssertNotNil(model.issuanceReceipt?.detailsError)
        XCTAssertFalse(model.issuanceReceiptComplete)
        XCTAssertNil(model.offerPreview)
        await client.setUnreadableID(nil)
        model.refreshIssuanceStatus()
        try await waitUntil { !model.isLoading }
        XCTAssertNil(model.issuanceReceipt?.detailsError)
        XCTAssertTrue(model.issuanceReceiptComplete)
    }

    func testPendingRegistrationDoesNotBlockStartupOrReceivingAndReconcilesAgain() async throws {
        let registration = SuspendedUpdate()
        let client = TransactionCodeWalletClient(transactionCode: nil)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {
            try await registration.update()
        })
        model.unlockForTests()
        try await waitUntilAsync { await registration.count == 1 }
        guard model.isReady && !model.isLoading else {
            await registration.complete()
            XCTFail("Apple's registration service must not gate wallet readiness")
            return
        }

        model.offerUrl = "openid-credential-offer://issuer.example"
        model.previewOffer()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        model.acceptOffer()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.credentials.map(\.id), ["credential-1"])
        XCTAssertEqual(model.lastReceivedCredentialIDs, ["credential-1"])
        XCTAssertFalse(model.isError)
        let countWhilePending = await registration.count
        XCTAssertEqual(countWhilePending, 1)

        await registration.complete()
        try await waitUntilAsync { await registration.count == 2 }
        await registration.complete(.failure(WalletError.internalFailure("Registration unavailable")))
        model.deleteCredential(id: "credential-1")
        try await waitUntilAsync { await registration.count == 3 }
        XCTAssertTrue(model.isReady)
        XCTAssertTrue(model.credentials.isEmpty)
        XCTAssertFalse(model.isError)
        await registration.complete()
    }

    func testResolvedHTTPSOfferPreparesOnceAndKeepsItsSelectionUntilClosed() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady && !model.isLoading }
        let url = URL(string: "https://issuer.example/offer?credential_offer_uri=https%3A%2F%2Fissuer.example%2F1")!
        model.openResolvedLink(url, kind: .offer)
        model.prepareExternalFlow()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        let preview = try XCTUnwrap(model.offerPreview)
        let configuration = try XCTUnwrap(preview.credentials.first).configurationID
        model.updateIssuanceCopies(configuration, 0)
        model.txCode = "1234"
        model.openResolvedLink(url, kind: .offer)
        model.prepareExternalFlow()
        let calls = await client.issuanceStartCalls
        XCTAssertEqual(calls, 1)
        XCTAssertEqual(model.issuanceCopyCounts[configuration], 0)
        XCTAssertEqual(model.txCode, "1234")
        XCTAssertTrue(model.closeExternalFlow())
        XCTAssertEqual(model.selectedTab, .credentials)
        XCTAssertNil(model.externalFlow)
    }

    func testExternalPresentationLinksPreserveTheURIAndIgnoreWebOffersAndRequests() {
        for scheme in ["openid4vp", "eu-eaap", "haip-vp"] {
            let model = WalletViewModel(walletClient: TransactionCodeWalletClient(transactionCode: nil), identityDocumentRegistrationUpdate: {})
            model.handleDeepLink(URL(string: "https://wallet.example/?request_uri=https%3A%2F%2Fexample.org")!)
            model.handleDeepLink(URL(string: "https://wallet.example/?credential_offer_uri=offer")!)
            XCTAssertNil(model.externalFlow)
            let url = URL(string: "\(scheme)://?request_uri=https%3A%2F%2Fexample.org")!
            model.handleDeepLink(url)
            XCTAssertEqual(model.externalFlow, .pending(url, .presentation))
        }
    }

    func testExternalLinkCannotReplaceNearbySession() {
        let model = WalletViewModel(walletClient: TransactionCodeWalletClient(transactionCode: nil), identityDocumentRegistrationUpdate: {})
        model.proximityPresentation.start()
        defer { model.proximityPresentation.dismiss() }
        XCTAssertTrue(model.proximityPresentation.active)
        model.handleDeepLink(URL(string: "openid4vp://external")!)
        XCTAssertNil(model.externalFlow)
        XCTAssertNotNil(model.incomingLinkNotice)
    }

    func testCallbackWithoutSessionExplainsRecoveryWithoutReplayingAnOffer() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil)
        let model = WalletViewModel(walletID: UUID().uuidString, walletClient: client, identityDocumentRegistrationUpdate: {})
        let url = URL(string: "openid://callback?code=orphan&state=lost")!
        model.handleDeepLink(url)
        XCTAssertEqual(model.externalFlow, .unavailableCallback(url))
        model.unlockForTests()
        try await waitUntil { model.isReady && !model.isLoading }
        model.prepareExternalFlow()
        let started = await client.issuanceStartCalls
        let continued = await client.issuanceContinuationCalls
        XCTAssertEqual(started, 0)
        XCTAssertEqual(continued, 0)
        XCTAssertTrue(model.closeExternalFlow())
    }

    func testExternalOfferWaitsForUnlockPreparesOnceAndKeepsReceiptUntilClosed() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        let url = URL(string: "openid-credential-offer://external")!
        model.handleDeepLink(url)
        model.prepareExternalFlow()
        let before = await client.issuanceStartCalls
        XCTAssertEqual(before, 0)
        model.unlockForTests()
        try await waitUntil { model.isReady && !model.isLoading }
        model.prepareExternalFlow()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        model.prepareExternalFlow()
        model.handleDeepLink(url)
        model.prepareExternalFlow()
        let prepared = await client.issuanceStartCalls
        let accepted = await client.issuanceContinuationCalls
        XCTAssertEqual(prepared, 1)
        XCTAssertEqual(accepted, 0)
        model.acceptOffer()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.selectedTab, .receive)
        XCTAssertNotNil(model.issuanceReceipt)
        XCTAssertEqual(model.lastReceivedCredentialIDs, ["credential-1"])
        XCTAssertTrue(model.closeExternalFlow())
        XCTAssertFalse(model.closeExternalFlow())
        XCTAssertEqual(model.selectedTab, .credentials)
    }

    func testExternalLinkCannotInterruptSending() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil, startsWithCredential: true,
            presentationActionDelayNanoseconds: 300_000_000)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady && !model.isLoading }
        let url = URL(string: "openid4vp://external")!
        model.handleDeepLink(url)
        model.prepareExternalFlow()
        try await waitUntil { model.presentationPreview != nil && !model.isLoading && model.paymentReview.canConfirm }
        model.submitPresentation()
        XCTAssertTrue(model.isLoading, "The assertion must exercise an active submission")
        XCTAssertFalse(model.closeExternalFlow())
        model.handleDeepLink(URL(string: "openid-credential-offer://replacement")!)
        XCTAssertEqual(model.externalFlow?.url, url)
        XCTAssertEqual(model.selectedTab, .present)
        XCTAssertNotNil(model.incomingLinkNotice)
        try await waitUntil { !model.isLoading }
        let calls = await client.presentationSubmitCalls
        XCTAssertEqual(calls, 1)
        XCTAssertTrue(model.closeExternalFlow())
    }

    func testClosingExternalPreviewDiscardsLateResolution() async throws {
        let client = TransactionCodeWalletClient(issuanceStartDelayNanoseconds: 200_000_000, transactionCode: nil)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady && !model.isLoading }
        model.handleDeepLink(URL(string: "openid-credential-offer://external")!)
        model.prepareExternalFlow()
        try await waitUntilAsync { await client.issuanceStartCalls == 1 }
        XCTAssertTrue(model.closeExternalFlow())
        try await waitUntilAsync { await client.cancelledIssuanceSessionIDs.count == 1 }
        XCTAssertNil(model.offerPreview)
        XCTAssertNil(model.externalFlow)
        let accepted = await client.issuanceContinuationCalls
        XCTAssertEqual(accepted, 0)
    }

    func testUncertainContinuationCannotResumeAndStatusRefreshOnlyReads() async throws {
        for status in [IssuanceContinuationStatus.remoteOutcomeUncertain, .storageOutcomeUncertain] {
            let client = TransactionCodeWalletClient(transactionCode: nil)
            let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
            model.unlockForTests()
            try await waitUntil { model.isReady }
            let pending = DeferredCredential(id: .init(rawValue: "pending")!, credentialConfigurationID: nil, intervalSeconds: nil, status: status)
            model.deferredCredentials = [pending]
            model.resumeDeferredCredential(pending)
            await Task.yield()
            XCTAssertFalse(model.isLoading)
            let before = await client.resumedDeferredCredentialIDs
            XCTAssertTrue(before.isEmpty)
            model.refreshIssuanceStatus()
            try await waitUntil { !model.isLoading }
            XCTAssertTrue(model.deferredCredentials.isEmpty)
            let after = await client.resumedDeferredCredentialIDs
            XCTAssertTrue(after.isEmpty)
        }
    }

    func testFailedLookupAndMissingDeliveryDoNotConfirmSave() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        let owner = IssuanceSessionID(rawValue: "transaction-code-session")!
        let item = DeferredCredential(id: .init(rawValue: "pending")!, credentialConfigurationID: "ExampleCredential",
            intervalSeconds: 5, status: .awaitingIssuer, retention: .init(sessionID: owner, persisted: false))
        model.deferredCredentials = [item]
        model.issuanceReceipt = IssuanceResultSummary(pendingIDs: [item.id], sessionID: owner)
        model.lastReceivedCredentialIDs = ["earlier"]
        await client.setPendingRead { throw WalletError.invalidInput("Unavailable") }
        model.resumeDeferredCredential(item)
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.issuanceReceipt?.pendingIDs, [item.id])
        XCTAssertTrue(model.deferredCredentials.isEmpty)
        let other = DeferredCredential(id: item.id, credentialConfigurationID: "ExampleCredential", intervalSeconds: 5,
            status: .awaitingIssuer, retention: .init(sessionID: IssuanceSessionID(rawValue: "other")!, persisted: true))
        await client.setPendingRead { [other] }
        model.refreshIssuanceStatus()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.issuanceReceipt?.contains(other), false)
        model.resumeDeferredCredential(other)
        XCTAssertFalse(model.isLoading)
        await client.setPendingRead { [item] }
        model.refreshIssuanceStatus()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.deferredCredentials, [item])
        await client.setPendingRead { [] }
        await client.setResults([.init(id: .init(rawValue: "other")!, saved: ["unrelated"], complete: true)])
        model.refreshIssuanceStatus()
        try await waitUntil { !model.isLoading }
        XCTAssertFalse(model.receiveCompleted)
        XCTAssertEqual(model.issuanceReceipt?.pendingIDs, [item.id])
        await client.setResults([.init(id: item.id, saved: ["second"], complete: true)])
        model.refreshIssuanceStatus()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.issuanceReceipt?.pendingIDs, [])
        XCTAssertEqual(model.lastReceivedCredentialIDs, ["earlier", "second"])
        XCTAssertTrue(model.receivedDetailsUnavailable)
        let calls = await client.resumedDeferredCredentialIDs
        XCTAssertEqual(calls, ["pending"])
    }

    func testReceiptKeepsEarlierSavedIdsAcrossContinuation() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil, deferWithProgress: true)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        let pending = DeferredCredential(id: .init(rawValue: "pending")!, credentialConfigurationID: "ExampleCredential", intervalSeconds: 5, status: .awaitingIssuer)
        model.deferredCredentials = [pending]
        model.issuanceReceipt = IssuanceResultSummary(pendingIDs: [.init(rawValue: "pending")!])
        model.lastReceivedCredentialIDs = ["earlier-saved"]
        model.resumeDeferredCredential(pending)
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.lastReceivedCredentialIDs, ["earlier-saved", "credential-1"])
        XCTAssertEqual(model.issuanceReceipt?.pendingIDs, [.init(rawValue: "pending")!])
        model.resumeDeferredCredential(pending)
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.lastReceivedCredentialIDs, ["earlier-saved", "credential-1"])
    }

    func testResumeRequiresAMatchingLiveDelivery() {
        let owner = IssuanceSessionID(rawValue: "session")!
        let item = DeferredCredential(id: .init(rawValue: "pending")!, credentialConfigurationID: "pid", intervalSeconds: 5,
            status: .awaitingIssuer, retention: .init(sessionID: owner, persisted: false))
        let outcome = IssuanceOutcome.deferred(sessionID: owner, stored: [], credentials: [item])
        let other = DeferredCredential(id: item.id, credentialConfigurationID: "pid", intervalSeconds: 5,
            status: .awaitingIssuer, retention: .init(sessionID: IssuanceSessionID(rawValue: "other")!, persisted: true))
        let unknown = DeferredCredential(id: item.id, credentialConfigurationID: "pid", intervalSeconds: 5)
        for live: [DeferredCredential]? in [nil, [], [other], [unknown]] {
            guard case let .deferred(_, _, pending) = outcome.withContinuations(live) else { return XCTFail() }
            XCTAssertEqual(pending.first?.id, item.id)
            XCTAssertEqual(pending.first?.retention, item.retention)
            XCTAssertEqual(pending.first?.canResume, false)
        }
        guard case let .deferred(_, _, pending) = outcome.withContinuations([item]) else { return XCTFail() }
        XCTAssertEqual(pending.first?.canResume, true)
    }

    func testRetainedPresentationDoesNotEraseNewIntervalOrUncertainFailure() {
        let pending = DeferredCredential(id: .init(rawValue: "pending")!, credentialConfigurationID: "pid", intervalSeconds: 15)
        let lost = IssuanceOutcome.failed(sessionID: IssuanceSessionID(rawValue: "session")!, error: .init(code: .remoteOutcomeUncertain, message: "Response lost"),
            stored: [.init(id: "saved")], deferredCredentials: [pending])
        guard case let .failed(_, _, saved, blocked) = lost.withContinuations([], resumingID: pending.id) else { return XCTFail() }
        XCTAssertEqual(saved.map(\.id), ["saved"])
        XCTAssertEqual(blocked.first?.status, .remoteOutcomeUncertain)
        let retained = DeferredCredential(id: pending.id, credentialConfigurationID: "pid", intervalSeconds: 5,
            status: .awaitingLocalSave, displayMetadataJSON: "{}")
        guard case let .failed(_, _, _, latest) = lost.withContinuations([retained], resumingID: pending.id) else { return XCTFail() }
        XCTAssertEqual(latest.first?.intervalSeconds, 15)
        XCTAssertEqual(latest.first?.status, .awaitingLocalSave)
        XCTAssertEqual(latest.first?.displayMetadataJSON, "{}")
    }

    func testCopySelectionIsExplicitBoundedAndForwardedForBothGrants() async throws {
        for grant in [IssuanceGrant.preAuthorizedCode, .authorizationCode] {
            let client = TransactionCodeWalletClient(transactionCode: nil, issuanceGrant: grant, batchSize: 3)
            let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
            model.unlockForTests()
            try await waitUntil { model.isReady }
            model.offerUrl = "openid-credential-offer://issuer.example"
            model.previewOffer()
            try await waitUntil { model.offerPreview != nil && !model.isLoading }
            XCTAssertEqual(model.issuanceCopyCounts["ExampleCredential"], 1)
            model.updateIssuanceCopies("ExampleCredential", 0)
            XCTAssertFalse(model.acceptOfferEnabled)
            model.updateIssuanceCopies("ExampleCredential", 99)
            XCTAssertEqual(model.issuanceCopyCounts["ExampleCredential"], 3)
            model.acceptOffer()
            try await waitUntil { !model.isLoading }
            let selections = await client.receivedIssuanceSelections
            XCTAssertEqual(selections.compactMap { $0 }.first?.first?.holders, .newKeys(count: 3))
        }
    }

    func testMixedImmediateAndDeferredOutcomeRefreshesSavedCredentials() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil, deferWithProgress: true)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        model.offerUrl = "openid-credential-offer://issuer.example"
        model.previewOffer()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        model.acceptOffer()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.credentials.map(\.id), ["credential-1"])
        XCTAssertEqual(model.lastReceivedCredentialIDs, ["credential-1"])
        XCTAssertEqual(model.deferredCredentials.map(\.id.rawValue), ["pending"])
        XCTAssertFalse(model.isError)
        XCTAssertEqual(model.statusMessage, "Saved credentials: 1. Pending targets: 1.")
        XCTAssertNil(model.offerPreview)
    }

    func testPartialFailureKeepsSavedCredentialsAndRecoversDeferredHandlesAfterReopening() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil, failWithProgress: true)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        model.offerUrl = "openid-credential-offer://issuer.example"
        model.previewOffer()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        model.acceptOffer()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.credentials.map(\.id), ["credential-1"])
        XCTAssertEqual(model.deferredCredentials.map(\.id.rawValue), ["pending"])
        XCTAssertNil(model.offerPreview)
        XCTAssertFalse(model.acceptOfferEnabled)
        XCTAssertTrue(model.statusMessage.contains("Saved credentials: 1. Pending targets: 1. Failed targets: 1. Not attempted: 2."))
        XCTAssertFalse(model.isStatusVisible(for: .receive))
        let reopened = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        reopened.unlockForTests()
        try await waitUntil { reopened.isReady }
        XCTAssertEqual(reopened.deferredCredentials, model.deferredCredentials)
    }

    func testTrustFailuresKeepTheEarlierCredentialAndExplainTheIssuerDecision() async throws {
        for (code, message) in [(IssuanceErrorCode.issuerNotTrusted, "The credential issuer is not trusted."),
                                (.issuerTrustUnavailable, "The configured trust source could not verify the issuer.")] {
            let client = TransactionCodeWalletClient(transactionCode: nil,
                firstAcceptanceFailure: .init(code: code, message: "diagnostic"), failWithProgress: true)
            let (model, _) = try await openReview(client)
            model.acceptOffer()
            try await waitUntil { !model.isLoading }
            XCTAssertEqual(model.receivedCredentials.map(\.id), ["credential-1"])
            XCTAssertEqual(model.issuanceReceipt?.problem?.message, message)
        }
    }

    func testMixedDeferredResumeRefreshesSavedCredentialsAndReportsPendingTargets() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil, deferWithProgress: true)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        let pending = DeferredCredential(id: .init(rawValue: "pending")!, credentialConfigurationID: "ExampleCredential", intervalSeconds: 5, status: .awaitingIssuer)
        model.deferredCredentials = [pending]
        XCTAssertTrue(model.credentials.isEmpty)
        model.resumeDeferredCredential(pending)
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.credentials.map(\.id), ["credential-1"])
        XCTAssertEqual(model.lastReceivedCredentialIDs, ["credential-1"])
        XCTAssertEqual(model.deferredCredentials, [pending])
        XCTAssertEqual(model.statusMessage, "Saved credentials: 1. Pending targets: 1.")
    }

    func testRequiredTransactionCodeIsPromptedAndForwardedOnce() async throws {
        let client = TransactionCodeWalletClient()
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.selectedTab = .receive
        viewModel.offerUrl = "openid-credential-offer://issuer.example"
        viewModel.previewOffer()
        viewModel.previewOffer()
        try await waitUntil { viewModel.offerPreview?.transactionCode != nil }
        viewModel.previewOffer()
        await Task.yield()

        let receiveCallsBeforeCode = await client.issuanceContinuationCalls
        let resolveCalls = await client.issuanceStartCalls
        XCTAssertFalse(viewModel.acceptOfferEnabled)
        XCTAssertEqual(receiveCallsBeforeCode, 0)
        XCTAssertEqual(resolveCalls, 1)

        viewModel.acceptOffer()
        await Task.yield()
        let receiveCallsAfterRejectedAccept = await client.issuanceContinuationCalls
        XCTAssertEqual(receiveCallsAfterRejectedAccept, 0)

        viewModel.txCode = " abc-123 "
        XCTAssertTrue(viewModel.acceptOfferEnabled)
        viewModel.acceptOffer()
        try await waitUntil { viewModel.receiveCompleted && !viewModel.isLoading }
        XCTAssertEqual(viewModel.selectedTab, .receive)
        XCTAssertNotNil(viewModel.issuanceReceipt)

        let receiveCalls = await client.issuanceContinuationCalls
        let receivedTxCodes = await client.receivedTxCodes
        XCTAssertEqual(receiveCalls, 1)
        XCTAssertEqual(receivedTxCodes, ["abc-123"])
        XCTAssertEqual(viewModel.receivedCredentials.map(\.id), ["credential-1"])
        XCTAssertEqual(viewModel.txCode, "")
        XCTAssertNil(viewModel.offerPreview?.transactionCode)
    }

    func testChangingOfferClearsTransactionCodeState() async throws {
        let client = TransactionCodeWalletClient()
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.offerUrl = "openid-credential-offer://issuer.example/first"
        viewModel.previewOffer()
        try await waitUntil { viewModel.offerPreview?.transactionCode != nil }
        viewModel.txCode = "1234"

        viewModel.offerUrl = "openid-credential-offer://issuer.example/second"

        XCTAssertNil(viewModel.offerPreview?.transactionCode)
        XCTAssertEqual(viewModel.txCode, "")
    }

    func testLostTokenResponseClosesOfferAndPreventsAnotherAccept() async throws {
        let failure = IssuanceFailure(code: .network, message: "The issuer could not be reached.")
        let client = TransactionCodeWalletClient(firstAcceptanceFailure: failure)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        model.offerUrl = "openid-credential-offer://issuer.example"
        model.previewOffer()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        model.txCode = "1234"
        model.acceptOffer()
        try await waitUntil { !model.isLoading }

        XCTAssertEqual(model.issuanceReceipt?.problem, failure)
        XCTAssertNil(model.offerPreview)
        XCTAssertFalse(model.acceptOfferEnabled)
        XCTAssertEqual(model.txCode, "")
        model.acceptOffer()
        try await waitUntil { !model.isLoading }
        let calls = await client.issuanceContinuationCalls
        XCTAssertEqual(calls, 1)
    }

    func testDismissedSigningOffersOnlyAnExplicitApproval() async throws {
        let (model, client) = try await signingReview()
        let target = try XCTUnwrap(model.signingTargets.first)
        model.updateIssuanceCopies(target.configurationID, 0)
        XCTAssertEqual(model.issuanceCopyCounts[target.configurationID], 1)
        XCTAssertTrue(model.acceptOfferEnabled)

        await client.failNextSigningApproval(
            .init(code: .storage, message: "Could not read the issuance session",
                  targetFailure: nil, retry: .signing)
        )
        model.acceptOffer()
        try await waitUntil { model.isError && !model.isLoading }
        XCTAssertEqual(model.signingTargets, [target])
        XCTAssertTrue(model.acceptOfferEnabled)
        let approvalsAfterFailure = await client.signingApprovals
        XCTAssertEqual(approvalsAfterFailure, 1)

        model.acceptOffer()
        try await waitUntil { model.receiveCompleted && !model.isLoading }
        let approvals = await client.signingApprovals
        let grantCalls = await client.issuanceContinuationCalls
        XCTAssertEqual(approvals, 2)
        XCTAssertEqual(grantCalls, 1)
        XCTAssertNil(model.offerPreview)
    }

    func testLockDuringSigningStatusReadPreservesEarlierDelivery() async throws {
        let (model, client) = try await offerBeforeSigning(withProgress: true)
        let read = SuspendedUpdate()
        await client.setPendingRead {
            try await read.update()
            return []
        }
        model.acceptOffer()
        try await waitUntilAsync { await read.count == 1 }
        model.lock()
        await read.complete()
        try await waitUntilAsync { await client.signingDeclineSessionIDs == ["transaction-code-session"] }
        let cancelled = await client.cancelledIssuanceSessionIDs
        XCTAssertTrue(cancelled.isEmpty)
        await client.setPendingRead(nil)
        model.unlockForTests()
        try await waitUntil { model.isReady && !model.isLoading }
        model.refreshIssuanceStatus()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.deferredCredentials.map(\.id.rawValue), ["pending"])
    }

    func testSigningKeepsAnUnconfirmedDeliveryOnTheReceiptWithoutOfferingAnotherAttempt() async throws {
        let (model, client) = try await signingReview(withProgress: true)
        let earlier = try XCTUnwrap(model.deferredCredentials.first)
        await client.setPendingRead { [] }
        model.acceptOffer()
        try await waitUntil { model.issuanceReceipt != nil && !model.isLoading }
        XCTAssertEqual(model.issuanceReceipt?.pendingIDs, [earlier.id])
        XCTAssertTrue(model.deferredCredentials.isEmpty)
        XCTAssertFalse(model.receiveCompleted)
        model.resumeDeferredCredential(earlier)
        let attempts = await client.resumedDeferredCredentialIDs
        XCTAssertTrue(attempts.isEmpty)
    }

    func testSuccessfulSigningReconcilesOnlyEarlierDeliveriesAfterAConfirmedRead() async throws {
        let unrelated = DeferredCredential(id: .init(rawValue: "other-session")!, credentialConfigurationID: "other", intervalSeconds: 5)
        let newDelivery = DeferredCredential(id: .init(rawValue: "new")!, credentialConfigurationID: "second", intervalSeconds: 5)
        let cases: [(deferred: Bool, next: [DeferredCredential], readFails: Bool)] = [
            (false, [], false), (true, [newDelivery], false), (true, [], false), (false, [], true)
        ]
        for (deferred, next, readFails) in cases {
            let (model, client) = try await signingReview(withProgress: true)
            let earlier = try XCTUnwrap(model.deferredCredentials.first)
            await client.setPendingRead { [earlier, unrelated] }
            model.refreshIssuanceStatus()
            try await waitUntil { !model.isLoading }
            await client.setPendingRead {
                if readFails { throw WalletError.invalidInput("Status unavailable") }
                return [unrelated] + next
            }
            if !readFails { await client.setResults([.init(id: earlier.id, saved: ["credential-1"], complete: true)]) }
            if deferred { await client.deferSigningApproval([earlier] + next) }
            model.acceptOffer()
            try await waitUntil { model.issuanceReceipt != nil && !model.isLoading }
            let expected = [unrelated] + (readFails ? [earlier] : next)
            XCTAssertEqual(Set(model.deferredCredentials.map(\.id)), Set(expected.map(\.id)))
            XCTAssertEqual(model.issuanceReceipt?.pendingIDs, readFails ? [earlier.id] : Set(next.map(\.id)))
            if deferred && next.isEmpty { XCTAssertTrue(model.receiveCompleted) }
        }
    }

    func testBrowserReturnAfterLockRestoresOfferForFreshAuthorization() async throws {
        let failure = IssuanceFailure(code: .crypto, message: "Token signing dismissed", retry: .offer)
        let client = TransactionCodeWalletClient(transactionCode: nil, issuanceGrant: .authorizationCode, firstAcceptanceFailure: failure)
        let (model, _) = try await openReview(client)
        model.acceptOffer()
        try await waitUntil { model.authorizationRequestURL != nil }
        model.authorizationRequestOpened()
        model.lock()
        model.unlockForTests()
        try await waitUntil { model.isReady }
        model.handleDeepLink(try XCTUnwrap(URL(string: "openid://callback?code=old&state=state-1")))
        try await waitUntil { model.acceptOfferEnabled && !model.isLoading }
        XCTAssertFalse(model.awaitingSigning)
        XCTAssertEqual(model.issuanceCopyCounts, ["ExampleCredential": 1])
        XCTAssertNil(model.authorizationRequestURL)
        model.acceptOffer()
        try await waitUntil { model.authorizationRequestURL != nil }
        let callbacks = await client.issuanceContinuationCalls
        XCTAssertEqual(callbacks, 1)
    }

    func testBrowserReturnAfterLockRestoresSigningWithoutReplayingOffer() async throws {
        let (model, client) = try await offerBeforeSigning(withProgress: false, grant: .authorizationCode)
        model.acceptOffer()
        try await waitUntil { model.authorizationRequestURL != nil }
        model.authorizationRequestOpened()
        model.lock()
        model.unlockForTests()
        try await waitUntil { model.isReady }
        await client.failNextSigningRead()
        model.handleDeepLink(try XCTUnwrap(URL(string: "openid://callback?code=code-1&state=state-1")))
        try await waitUntil { model.issuanceReceipt?.pendingReview != nil && !model.isLoading }
        XCTAssertFalse(model.acceptOfferEnabled)
        let receiptError = try XCTUnwrap(model.issuanceReceipt?.detailsError)
        XCTAssertFalse(model.isStatusVisible(for: .receive))

        await client.failNextSigningRead()
        model.refreshIssuanceStatus()
        try await waitUntil { !model.isLoading }
        XCTAssertEqual(model.statusMessage(for: .receive), receiptError)
        XCTAssertTrue(model.isStatusVisible(for: .receive))

        model.refreshIssuanceStatus()
        try await waitUntil { model.awaitingSigning && !model.isLoading }
        XCTAssertNil(model.issuanceReceipt)
        XCTAssertEqual(model.offerPreview?.issuer.identifier, "https://issuer.example")
        XCTAssertEqual(model.issuanceCopyCounts["ExampleCredential"], 2)
        model.acceptOffer()
        try await waitUntil { model.receiveCompleted && !model.isLoading }
        let approvals = await client.signingApprovals
        let callbacks = await client.issuanceContinuationCalls
        XCTAssertEqual(approvals, 1)
        XCTAssertEqual(callbacks, 1)
    }

    func testRepeatedBrowserReturnLeavesSigningForExplicitApproval() async throws {
        let (model, client) = try await offerBeforeSigning(withProgress: false, grant: .authorizationCode)
        let callback = try XCTUnwrap(URL(string: "openid://callback?code=code-1&state=state-1"))
        model.handleDeepLink(callback)
        XCTAssertFalse(model.isLoading)
        model.acceptOffer()
        try await waitUntil { model.authorizationRequestURL != nil }
        model.authorizationRequestOpened()
        model.handleDeepLink(callback)
        try await waitUntil { model.awaitingSigning && !model.isLoading }
        model.handleDeepLink(callback)
        try await waitUntil { !model.isLoading }
        let callbacks = await client.issuanceContinuationCalls
        XCTAssertEqual(callbacks, 1)
        XCTAssertTrue(model.awaitingSigning)
        model.acceptOffer()
        try await waitUntil { model.receiveCompleted && !model.isLoading }
        let approvals = await client.signingApprovals
        XCTAssertEqual(approvals, 1)
    }

    func testCollectedDeliveryStaysRemovedWhenSigningExpiresDuringAStatusReadFailure() async throws {
        for refreshOnly in [false, true] {
            let (model, client) = try await signingReview(withProgress: true)
            let saved = try XCTUnwrap(model.lastReceivedCredentialIDs.first)
            let targets = model.signingTargets
            let copies = model.issuanceCopyCounts
            XCTAssertEqual(model.deferredCredentials.map(\.id.rawValue), ["pending"])
            await client.setPendingRead { [] }
            await client.setResults([.init(id: .init(rawValue: "pending")!, saved: [saved], complete: true)])
            if refreshOnly {
                model.refreshIssuanceStatus()
            } else {
                await client.failNextSigningApproval(.init(code: .storage, message: "Could not read session", retry: .signing))
                model.acceptOffer()
            }
            try await waitUntil { !model.isLoading }
            XCTAssertTrue(model.deferredCredentials.isEmpty)
            XCTAssertEqual(model.signingTargets, targets)
            XCTAssertEqual(model.issuanceCopyCounts, copies)
            await client.setPendingRead { throw WalletError.invalidInput("Status unavailable") }
            await client.failNextSigningApproval(.init(code: .invalidSession, message: "Session expired"))
            model.acceptOffer()
            try await waitUntil { model.issuanceReceipt != nil && !model.isLoading }
            XCTAssertEqual(model.issuanceReceipt?.problem?.code, .invalidSession)
            XCTAssertEqual(model.lastReceivedCredentialIDs, [saved])
            XCTAssertEqual(model.issuanceReceipt?.pendingIDs, [])
            XCTAssertTrue(model.deferredCredentials.isEmpty)
        }
    }

    func testExpiredSigningRetainsEarlierSavedAndDeferredCredentials() async throws {
        let (model, client) = try await signingReview(withProgress: true)
        let saved = try XCTUnwrap(model.lastReceivedCredentialIDs.first)
        await client.failNextSigningApproval(.init(code: .invalidSession, message: "Session expired"))
        model.acceptOffer()
        try await waitUntil { model.issuanceReceipt != nil && !model.isLoading }
        XCTAssertFalse(model.awaitingSigning)
        XCTAssertNil(model.offerPreview)
        XCTAssertEqual(model.lastReceivedCredentialIDs, [saved])
        XCTAssertEqual(model.issuanceReceipt?.pendingIDs, [.init(rawValue: "pending")!])
        XCTAssertEqual(model.issuanceReceipt?.problem?.code, .invalidSession)
    }

    func testSigningDeclineKeepsReviewUntilTheWalletConfirmsCancellation() async throws {
        let (model, client) = try await signingReview()
        let sessionID = "transaction-code-session"
        let storageFailure = IssuanceOutcome.failed(
            sessionID: IssuanceSessionID(rawValue: sessionID), error: .init(code: .storage, message: "Storage temporarily unavailable"),
            stored: [], deferredCredentials: []
        )
        let original = model.externalFlow
        for link in ["openid-credential-offer://different", "openid4vp://verifier"] {
            model.handleDeepLink(try XCTUnwrap(URL(string: link)))
            XCTAssertEqual(model.externalFlow, original)
            XCTAssertNotNil(model.incomingLinkNotice)
            XCTAssertTrue(model.acceptOfferEnabled)
            let declines = await client.signingDeclineSessionIDs
            XCTAssertTrue(declines.isEmpty)
            model.incomingLinkNotice = nil
        }
        for reply: Result<IssuanceOutcome, WalletError> in [
            .success(storageFailure), .failure(.invalidInput("Could not open wallet"))
        ] {
            await client.setNextSigningDecline(reply)
            XCTAssertTrue(model.closeExternalFlow())
            XCTAssertTrue(model.isLoading)
            XCTAssertNotNil(model.offerPreview)
            try await waitUntil { model.isError && !model.isLoading }
            XCTAssertNotNil(model.externalFlow)
            XCTAssertTrue(model.statusMessage.contains("Could not decline signing"))
            XCTAssertTrue(model.awaitingSigning)
            XCTAssertTrue(model.acceptOfferEnabled)
        }

        model.declineOffer()
        try await waitUntil { model.offerPreview == nil && !model.isLoading }
        XCTAssertNil(model.externalFlow)
        XCTAssertEqual(model.statusMessage, "Credential offer declined")
        XCTAssertEqual(model.selectedTab, .credentials)
        let declinedIDs = await client.signingDeclineSessionIDs
        let ordinaryCancelledIDs = await client.cancelledIssuanceSessionIDs
        XCTAssertEqual(declinedIDs, Array(repeating: sessionID, count: 3))
        XCTAssertTrue(ordinaryCancelledIDs.isEmpty)

        let presentation = try XCTUnwrap(URL(string: "openid4vp://verifier"))
        model.handleDeepLink(presentation)
        XCTAssertEqual(model.externalFlow, .pending(presentation, .presentation))
    }

    func testRejectedTransactionCodeCanBeCorrectedOnTheSameOffer() async throws {
        let failure = IssuanceFailure(code: .issuerResponse, message: "Transaction code rejected", retry: .offer)
        let client = TransactionCodeWalletClient(firstAcceptanceFailure: failure)
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        model.offerUrl = "openid-credential-offer://issuer.example"
        model.previewOffer()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        model.txCode = "wrong"
        model.acceptOffer()
        try await waitUntil { !model.isLoading }

        XCTAssertEqual(model.statusMessage, failure.message)
        XCTAssertTrue(model.acceptOfferEnabled)
        model.txCode = "correct"
        model.acceptOffer()
        try await waitUntil { model.receiveCompleted && !model.isLoading }
        let codes = await client.receivedTxCodes
        let starts = await client.issuanceStartCalls
        let selections = await client.receivedIssuanceSelections
        guard selections.count == 2 else { return XCTFail("Expected acceptance and one retry") }
        XCTAssertNotNil(selections[0])
        XCTAssertEqual(selections[0], selections[1])
        XCTAssertEqual(codes, ["wrong", "correct"])
        XCTAssertEqual(starts, 1)
    }

    func testNumericTransactionCodeIsFilteredCappedAndValidated() async throws {
        let client = TransactionCodeWalletClient(
            transactionCode: IssuanceTransactionCode(inputMode: "numeric", length: 6, descriptionText: nil)
        )
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.offerUrl = "openid-credential-offer://issuer.example"
        viewModel.previewOffer()
        try await waitUntil { viewModel.offerPreview?.transactionCode != nil }
        viewModel.updateTxCode("12a34")

        XCTAssertEqual(viewModel.txCode, "1234")
        XCTAssertFalse(viewModel.acceptOfferEnabled)

        viewModel.updateTxCode("12a345678")

        XCTAssertEqual(viewModel.txCode, "123456")
        XCTAssertTrue(viewModel.acceptOfferEnabled)
    }

    func testConcurrentFirstUseOpensOneWalletAndReleasesItsStorageOnErase() async throws {
        let client = SDKWalletClient(configuration: .success(.init(walletID: UUID().uuidString)))
        async let first = client.credentialSummaries()
        async let second = client.credentialSummaries()
        _ = try await (first, second)
        try await client.deleteLocalData()
    }

    func testReplacingTheSceneReleasesItsWalletForReset() async throws {
        let config = WalletConfiguration(walletID: UUID().uuidString)
        let replacement = SDKWalletClient(configuration: .success(config))
        var original: SDKWalletClient? = SDKWalletClient(configuration: .success(config))
        _ = try await original?.credentialSummaries()
        do {
            try await replacement.deleteLocalData()
            XCTFail("An open scene still owns this wallet")
        } catch WalletError.storageInUse {}

        original = nil
        // Scene teardown closes the handle asynchronously. Only a busy refusal is safe to retry.
        let deadline = Date().addingTimeInterval(5)
        while true {
            do {
                try await replacement.deleteLocalData()
                return
            } catch WalletError.storageInUse where Date() < deadline {
                try await Task.sleep(nanoseconds: 20_000_000)
            }
        }
    }

    func testBrowserSetupResendsTheBatchAfterAnUnreadableReview() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil, issuanceGrant: .authorizationCode,
            authorizationFailure: .network, reviewState: .accepted, failFirstLookup: true, batchSize: 2)
        let model = WalletViewModel(walletID: UUID().uuidString, walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        model.offerUrl = "openid-credential-offer://issuer.example"
        model.previewOffer()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        model.updateIssuanceCopies("ExampleCredential", 2)
        model.acceptOffer()
        try await waitUntil { model.isError }
        XCTAssertTrue(model.statusMessage.contains(WalletError.network.localizedDescription))
        XCTAssertTrue(model.acceptOfferEnabled)
        model.updateIssuanceCopies("ExampleCredential", 1)
        XCTAssertEqual(model.issuanceCopyCounts["ExampleCredential"], 2)
        model.acceptOffer()
        try await waitUntil { model.authorizationRequestURL != nil }

        let selections = await client.receivedIssuanceSelections
        let attempts = await client.lookupAttempts
        XCTAssertEqual(attempts, 1)
        guard selections.count == 2 else { return XCTFail("Expected acceptance and one retry") }
        XCTAssertEqual(selections[0]?.first?.holders, .newKeys(count: 2))
        XCTAssertEqual(selections[0], selections[1])
        let cancelled = await client.cancelledIssuanceSessionIDs
        XCTAssertTrue(cancelled.isEmpty)
    }

    func testAuthorizationCodeOfferCanRestartAfterSetupFailure() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil, issuanceGrant: .authorizationCode, authorizationFailure: .invalidInput("Authorization unavailable"))
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.offerUrl = "openid-credential-offer://issuer.example"
        viewModel.previewOffer()
        try await waitUntil { viewModel.offerPreview?.grant == .authorizationCode }

        viewModel.acceptOffer()
        try await waitUntilAsync { await client.cancelledIssuanceSessionIDs.count == 1 }
        XCTAssertNil(viewModel.offerPreview)
        viewModel.previewOffer()
        try await waitUntil { viewModel.offerPreview != nil && !viewModel.isLoading }
        viewModel.acceptOffer()
        try await waitUntil { viewModel.authorizationRequestURL != nil }

        XCTAssertEqual(viewModel.authorizationRequestURL, URL(string: "https://issuer.example/authorize"))
        let issuanceContinuationCalls = await client.issuanceContinuationCalls
        XCTAssertEqual(issuanceContinuationCalls, 0)
    }

    func testAuthorizationCodeOfferResumesAfterColdReturnAndUnlock() async throws {
        let client = TransactionCodeWalletClient(transactionCode: nil, issuanceGrant: .authorizationCode)
        let walletID = UUID().uuidString
        let viewModel = WalletViewModel(walletID: walletID, walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.offerUrl = "openid-credential-offer://issuer.example"
        viewModel.previewOffer()
        try await waitUntil { viewModel.offerPreview?.grant == .authorizationCode }

        viewModel.acceptOffer()
        try await waitUntil { viewModel.authorizationRequestURL != nil }

        XCTAssertEqual(viewModel.authorizationRequestURL, URL(string: "https://issuer.example/authorize"))
        let issuanceContinuationCalls = await client.issuanceContinuationCalls
        XCTAssertEqual(issuanceContinuationCalls, 0)

        let callback = try XCTUnwrap(URL(string: "openid://callback?code=code&state=expected"))
        let reopened = WalletViewModel(walletID: walletID, walletClient: client, identityDocumentRegistrationUpdate: {})
        reopened.handleDeepLink(try XCTUnwrap(URL(string: "openid://callback?code=code&state=unrelated")))
        XCTAssertNil(reopened.externalFlow)
        let callsBeforeUnlock = await client.issuanceContinuationCalls
        XCTAssertEqual(callsBeforeUnlock, 0)
        reopened.unlockForTests()
        try await waitUntil { reopened.isError && !reopened.isLoading }
        XCTAssertNil(reopened.issuanceReceipt)
        reopened.handleDeepLink(callback)
        try await waitUntil { reopened.receiveCompleted }
        let starts = await client.issuanceStartCalls
        XCTAssertEqual(starts, 1)
        reopened.handleDeepLink(callback)
        XCTAssertEqual(reopened.externalFlow, .unavailableCallback(callback))
    }

    func testMissingProviderChoiceStopsOfferUntilExplicitOptOut() async throws {
        let store = DemoProviderStore(walletID: UUID().uuidString)
        defer {
            try? store.setResetting(true)
            try? store.finishReset {}
        }
        let client = TransactionCodeWalletClient()
        let model = WalletViewModel(walletClient: client, providerStore: store, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady && !model.isLoading }
        model.offerUrl = "openid-credential-offer://issuer.example"
        model.previewOffer()
        XCTAssertEqual(model.statusMessage, DemoProviderRepair.completeSetup.localizedDescription)
        let starts = await client.issuanceStartCalls
        XCTAssertEqual(starts, 0)
        try store.stage(.none, token: "")
        try store.finishSetup()
        model.previewOffer()
        try await waitUntil { model.offerPreview != nil }
    }

    func testOfferStatusUsesOnlyTheFailureCategory() async throws {
        let client = TransactionCodeWalletClient()
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady && !model.isLoading }
        model.offerUrl = "openid-credential-offer://issuer.example/private-reference"
        for (error, message) in [
            (WalletError.invalidInput("private-input"), "Could not read this credential offer. Check the link with the issuer."),
            (.internalFailure("private-response"), "Could not open this credential offer. Try again or contact the issuer."),
            (.storage("private-read"), "Wallet storage is unavailable. Try opening the offer again later."),
            (.storageInUse("private-storage"), "Wallet storage is unavailable. Try opening the offer again later.")
        ] {
            await client.failNextOffer(error)
            model.previewOffer()
            try await waitUntil { !model.isLoading }
            XCTAssertTrue(model.isError)
            XCTAssertNil(model.offerPreview)
            XCTAssertEqual(model.statusMessage, message)
        }
    }

    func testStaleIssuanceStartCannotOverwriteIncomingDeepLink() async throws {
        let client = TransactionCodeWalletClient(issuanceStartDelayNanoseconds: 100_000_000)
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.offerUrl = "openid-credential-offer://issuer.example/original"
        viewModel.previewOffer()
        viewModel.handleDeepLink(URL(string: "openid-credential-offer://issuer.example/replacement")!)
        try await waitUntilAsync { await client.cancelledIssuanceSessionIDs.count == 1 }

        XCTAssertEqual(viewModel.offerUrl, "openid-credential-offer://issuer.example/replacement")
        XCTAssertNil(viewModel.offerPreview?.transactionCode)
        XCTAssertFalse(viewModel.isLoading)
        XCTAssertFalse(viewModel.isError)
    }

    func testLockClearsActiveOfferReviewAndDoesNotRebootstrap() async throws {
        let client = TransactionCodeWalletClient()
        let pinStore = InMemoryDemoPinStore()
        try await pinStore.setPin("1234")
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {}, pinStore: pinStore)
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }
        let bootstrapCallsAfterUnlock = await client.bootstrapCalls
        XCTAssertEqual(bootstrapCallsAfterUnlock, 1)

        viewModel.selectedTab = .receive
        viewModel.offerUrl = "openid-credential-offer://issuer.example"
        viewModel.previewOffer()
        try await waitUntil { viewModel.offerPreview != nil }
        viewModel.receiveCompleted = true
        viewModel.presentationCompleted = true
        let receiveResetKey = viewModel.receiveNavigationResetKey
        let presentationResetKey = viewModel.presentationNavigationResetKey

        viewModel.lock()

        XCTAssertEqual(viewModel.auth, .login)
        XCTAssertTrue(viewModel.isReady)
        XCTAssertEqual(viewModel.offerUrl, "")
        XCTAssertEqual(viewModel.txCode, "")
        XCTAssertNil(viewModel.offerPreview)
        XCTAssertNil(viewModel.presentationPreviewResult)
        XCTAssertTrue(viewModel.selectedPresentationCredentialOptions.isEmpty)
        XCTAssertTrue(viewModel.selectedPresentationDisclosureOptions.isEmpty)
        XCTAssertTrue(viewModel.lastReceivedCredentialIDs.isEmpty)
        XCTAssertFalse(viewModel.receiveCompleted)
        XCTAssertFalse(viewModel.presentationCompleted)
        XCTAssertNil(viewModel.pendingPresentationContinuationURL)
        XCTAssertNil(viewModel.pendingPresentationFormPostHTML)
        XCTAssertEqual(viewModel.receiveNavigationResetKey, receiveResetKey + 1)
        XCTAssertEqual(viewModel.presentationNavigationResetKey, presentationResetKey + 1)
        XCTAssertFalse(viewModel.isLoading)
        XCTAssertFalse(viewModel.isError)
        XCTAssertEqual(viewModel.statusMessage, "Wallet ready")

        viewModel.pin = "1234"
        viewModel.submitPin()
        try await waitUntil { viewModel.auth == .unlocked }
        XCTAssertTrue(viewModel.isReady)
        let bootstrapCallsAfterRelock = await client.bootstrapCalls
        XCTAssertEqual(bootstrapCallsAfterRelock, bootstrapCallsAfterUnlock)
    }

    func testPresentationDeepLinkCancelsActiveIssuanceSession() async throws {
        let client = TransactionCodeWalletClient(startsWithCredential: true)
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.offerUrl = "openid-credential-offer://issuer.example"
        viewModel.previewOffer()
        try await waitUntil { viewModel.offerPreview != nil }
        let receiveResetKey = viewModel.receiveNavigationResetKey

        viewModel.handleDeepLink(URL(string: "openid4vp://verifier.example")!)
        try await waitUntilAsync {
            let sessionIDs = await client.cancelledIssuanceSessionIDs
            return !sessionIDs.isEmpty
        }

        let cancelledSessionIDs = await client.cancelledIssuanceSessionIDs
        XCTAssertEqual(cancelledSessionIDs, ["transaction-code-session"])
        XCTAssertNil(viewModel.offerPreview)
        XCTAssertEqual(viewModel.receiveNavigationResetKey, receiveResetKey + 1)
        XCTAssertEqual(viewModel.selectedTab, .present)
    }

    func testPresentationPreviewIsSingleFlight() async throws {
        let client = TransactionCodeWalletClient(
            startsWithCredential: true,
            presentationPreviewDelayNanoseconds: 100_000_000
        )
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.presentationRequestUrl = "openid4vp://verifier.example"
        viewModel.previewPresentation()
        viewModel.previewPresentation()
        try await waitUntil { viewModel.presentationPreview != nil }
        viewModel.previewPresentation()
        await Task.yield()

        let previewCalls = await client.presentationPreviewCalls
        XCTAssertEqual(previewCalls, 1)
    }

    func testStartingNewPresentationDiscardsLateResolvedPreview() async throws {
        let client = TransactionCodeWalletClient(
            startsWithCredential: true,
            presentationPreviewDelayNanoseconds: 100_000_000
        )
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.presentationRequestUrl = "openid4vp://verifier.example"
        viewModel.previewPresentation()
        viewModel.startNewPresentationFlow()
        try await waitUntilAsync {
            let handles = await client.discardedPresentationPreviewHandles
            return !handles.isEmpty
        }

        let discardedHandles = await client.discardedPresentationPreviewHandles
        XCTAssertEqual(discardedHandles, [try! PresentationPreviewHandle(value: "transaction-code-presentation-preview")])
        XCTAssertNil(viewModel.presentationPreview)
        XCTAssertFalse(viewModel.isLoading)
    }

    func testPresentationActionsAreSingleFlightAndCannotOverwriteReset() async throws {
        let client = TransactionCodeWalletClient(
            startsWithCredential: true,
            presentationActionDelayNanoseconds: 100_000_000
        )
        let viewModel = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.presentationRequestUrl = "openid4vp://verifier.example"
        viewModel.previewPresentation()
        try await waitUntil { viewModel.presentationPreview != nil && viewModel.paymentReview.canConfirm }

        viewModel.submitPresentation()
        viewModel.submitPresentation()
        viewModel.rejectPresentation(try XCTUnwrap(viewModel.presentationPreview?.previewHandle))
        try await waitUntilAsync { await client.presentationSubmitCalls == 1 }

        viewModel.startNewPresentationFlow()
        try await Task.sleep(nanoseconds: 150_000_000)

        let submitCalls = await client.presentationSubmitCalls
        let rejectCalls = await client.presentationRejectCalls
        XCTAssertEqual(submitCalls, 1)
        XCTAssertEqual(rejectCalls, 0)
        XCTAssertNil(viewModel.presentationPreview)
        XCTAssertFalse(viewModel.isLoading)
        XCTAssertEqual(viewModel.statusMessage, "Wallet ready")
    }

    func testOptionalSetupPersistsAndAppliesSelectedSigningProtection() async throws {
        let client = TransactionCodeWalletClient()
        let store = InMemoryWalletDemoSigningProtectionStore()
        let viewModel = WalletViewModel(
            signingProtectionMode: .optional,
            signingProtectionStore: store,
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )

        viewModel.selectSigningProtection(.none)
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        XCTAssertEqual(store.load(), WalletDemoSigningProtection.none)
        XCTAssertEqual(viewModel.appliedSigningProtection, WalletDemoSigningProtection.none)
        let protections = await client.bootstrappedSigningProtections
        XCTAssertEqual(protections, [.none])
    }

    func testPinSetupDoesNotDependOnSigningBiometricEnrollment() async throws {
        let client = TransactionCodeWalletClient()
        await client.setSigningProtectionAvailability(.biometricNotEnrolled)
        let viewModel = WalletViewModel(
            signingProtectionMode: .required,
            signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(),
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )

        try await waitUntil { viewModel.biometricSigningAvailability == .biometricNotEnrolled }
        viewModel.unlockForTests()
        try await waitUntil { viewModel.auth == .unlocked }
        XCTAssertNil(viewModel.pinError)
    }

    func testUnavailableBiometricSigningCannotBeSelectedButNoneRemainsSelectable() async throws {
        let client = TransactionCodeWalletClient()
        await client.setSigningProtectionAvailability(.biometricNotEnrolled)
        let viewModel = WalletViewModel(
            signingProtectionMode: .optional,
            signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(),
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )
        try await waitUntil { viewModel.biometricSigningAvailability == .biometricNotEnrolled }

        viewModel.selectSigningProtection(.none)
        viewModel.selectSigningProtection(.biometric)

        XCTAssertEqual(viewModel.selectedSigningProtection, .none)
    }

    func testForegroundWarningTracksAppliedBiometricSigningAvailability() async throws {
        let client = TransactionCodeWalletClient()
        let viewModel = WalletViewModel(
            signingProtectionMode: .optional,
            signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(.biometric),
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }
        await client.setSigningProtectionAvailability(.biometricNotEnrolled)

        viewModel.handleApplicationBecameActive()
        try await waitUntil { viewModel.signingProtectionWarning != nil }

        XCTAssertEqual(viewModel.biometricSigningAvailability, .biometricNotEnrolled)
        XCTAssertTrue(viewModel.signingProtectionWarning?.contains("cannot be used again") == true)

        viewModel.dismissSigningProtectionWarning()
        XCTAssertNil(viewModel.signingProtectionWarning)

        await client.setSigningProtectionAvailability(.available)
        viewModel.handleApplicationBecameActive()
        try await waitUntil { viewModel.biometricSigningAvailability == .available }
        XCTAssertNil(viewModel.signingProtectionWarning)
    }

    func testDisabledModeStillWarnsUntilExistingBiometricWalletIsReprovisioned() async throws {
        let client = TransactionCodeWalletClient()
        await client.setNextReportedSigningProtection(.biometric)
        let viewModel = WalletViewModel(
            signingProtectionMode: .disabled,
            signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(
                WalletDemoSigningProtection.none
            ),
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }
        await client.setSigningProtectionAvailability(.biometricNotEnrolled)

        viewModel.handleApplicationBecameActive()
        try await waitUntil { viewModel.signingProtectionWarning != nil }

        XCTAssertEqual(viewModel.appliedSigningProtection, .biometric)
        XCTAssertTrue(viewModel.signingProtectionWarning?.contains("reset the wallet") == true)
    }

    func testRequiredModeWarningDoesNotOfferAProhibitedSigningChoice() async throws {
        let client = TransactionCodeWalletClient()
        let viewModel = WalletViewModel(
            signingProtectionMode: .required,
            signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(.biometric),
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }
        await client.setSigningProtectionAvailability(.biometricNotEnrolled)

        viewModel.handleApplicationBecameActive()
        try await waitUntil { viewModel.signingProtectionWarning != nil }

        XCTAssertTrue(viewModel.signingProtectionWarning?.contains("required by app configuration") == true)
        XCTAssertFalse(viewModel.signingProtectionWarning?.contains("reset the wallet") == true)
    }

    func testForegroundWarningWaitsUntilPinUnlock() async throws {
        let client = TransactionCodeWalletClient()
        let viewModel = WalletViewModel(
            signingProtectionMode: .optional,
            signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(.biometric),
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }
        viewModel.lock()
        await client.setSigningProtectionAvailability(.biometricNotEnrolled)

        viewModel.handleApplicationBecameActive()
        try await waitUntil { viewModel.biometricSigningAvailability == .biometricNotEnrolled }
        XCTAssertNil(viewModel.signingProtectionWarning)

        viewModel.pin = "1234"
        viewModel.submitPin()
        try await waitUntil { viewModel.auth == .unlocked }

        XCTAssertTrue(viewModel.signingProtectionWarning?.contains("cannot be used again") == true)
    }

    func testUnavailableSigningProtectionDoesNotReplaceWallet() async throws {
        let client = TransactionCodeWalletClient()
        let store = InMemoryWalletDemoSigningProtectionStore(WalletDemoSigningProtection.none)
        let viewModel = WalletViewModel(
            signingProtectionMode: .optional,
            signingProtectionStore: store,
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }
        await client.setSigningProtectionAvailability(.biometricNotEnrolled)

        viewModel.requestSigningProtectionChange(.biometric)
        try await waitUntil { viewModel.signingProtectionError != nil }

        XCTAssertEqual(viewModel.selectedSigningProtection, .none)
        XCTAssertNil(viewModel.pendingSigningProtectionChange)
        let deleteCalls = await client.deleteLocalDataCalls
        XCTAssertEqual(deleteCalls, 0)
    }

    func testConfirmedSigningProtectionChangeReprovisionsWallet() async throws {
        let client = TransactionCodeWalletClient()
        let store = InMemoryWalletDemoSigningProtectionStore(.biometric)
        let viewModel = WalletViewModel(
            signingProtectionMode: .optional,
            signingProtectionStore: store,
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }

        viewModel.requestSigningProtectionChange(WalletDemoSigningProtection.none)
        try await waitUntil {
            viewModel.pendingSigningProtectionChange == WalletDemoSigningProtection.none
        }
        viewModel.confirmSigningProtectionChange()
        try await waitUntilAsync { await client.deleteLocalDataCalls == 1 }
        try await waitUntil { viewModel.isReady && !viewModel.isChangingSigningProtection }

        XCTAssertEqual(store.load(), WalletDemoSigningProtection.none)
        XCTAssertEqual(viewModel.appliedSigningProtection, WalletDemoSigningProtection.none)
        let protections = await client.bootstrappedSigningProtections
        XCTAssertEqual(protections, [.biometric, .none])
    }

    func testFailedReprovisionKeepsTargetAndCanBeRetried() async throws {
        let client = TransactionCodeWalletClient()
        let store = InMemoryWalletDemoSigningProtectionStore(.biometric)
        let viewModel = WalletViewModel(
            signingProtectionMode: .optional,
            signingProtectionStore: store,
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }
        await client.failNextBootstrap()

        viewModel.requestSigningProtectionChange(WalletDemoSigningProtection.none)
        try await waitUntil {
            viewModel.pendingSigningProtectionChange == WalletDemoSigningProtection.none
        }
        viewModel.confirmSigningProtectionChange()
        try await waitUntil { !viewModel.isChangingSigningProtection && viewModel.signingProtectionError != nil }

        XCTAssertFalse(viewModel.isReady)
        XCTAssertEqual(store.load(), WalletDemoSigningProtection.none)

        viewModel.requestSigningProtectionChange(WalletDemoSigningProtection.none)
        try await waitUntil { viewModel.isReady }

        XCTAssertEqual(viewModel.appliedSigningProtection, WalletDemoSigningProtection.none)
        let deleteCalls = await client.deleteLocalDataCalls
        XCTAssertEqual(deleteCalls, 2)
    }

    func testReprovisionFailsClosedWhenWalletReportsDifferentAppliedPolicy() async throws {
        let client = TransactionCodeWalletClient()
        let viewModel = WalletViewModel(
            signingProtectionMode: .optional,
            signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(.biometric),
            walletClient: client,
            identityDocumentRegistrationUpdate: {}
        )
        viewModel.unlockForTests()
        try await waitUntil { viewModel.isReady }
        await client.setNextReportedSigningProtection(.biometric)

        viewModel.requestSigningProtectionChange(WalletDemoSigningProtection.none)
        try await waitUntil {
            viewModel.pendingSigningProtectionChange == WalletDemoSigningProtection.none
        }
        viewModel.confirmSigningProtectionChange()
        try await waitUntil { !viewModel.isChangingSigningProtection && viewModel.signingProtectionError != nil }

        XCTAssertFalse(viewModel.isReady)
        XCTAssertTrue(
            viewModel.signingProtectionError?.contains("did not apply the selected signing protection") == true
        )
    }

    private func offerBeforeSigning(withProgress: Bool, grant: IssuanceGrant = .preAuthorizedCode) async throws -> (WalletViewModel, TransactionCodeWalletClient) {
        let target = IssuanceCredentialTarget(configurationID: "ExampleCredential")
        let failure = IssuanceFailure(
            code: .crypto, message: "Signing was dismissed",
            targetFailure: .init(target: target, stage: .proof, notAttempted: []),
            retry: .signing
        )
        let client = TransactionCodeWalletClient(transactionCode: nil, issuanceGrant: grant, firstAcceptanceFailure: failure, failWithProgress: withProgress)
        return try await openReview(client)
    }

    private func openReview(_ client: TransactionCodeWalletClient) async throws -> (WalletViewModel, TransactionCodeWalletClient) {
        let model = WalletViewModel(walletClient: client, identityDocumentRegistrationUpdate: {})
        model.unlockForTests()
        try await waitUntil { model.isReady }
        let url = try XCTUnwrap(URL(string: "openid-credential-offer://issuer.example"))
        model.openResolvedLink(url, kind: .offer)
        model.prepareExternalFlow()
        try await waitUntil { model.offerPreview != nil && !model.isLoading }
        return (model, client)
    }

    private func signingReview(withProgress: Bool = false) async throws -> (WalletViewModel, TransactionCodeWalletClient) {
        let (model, client) = try await offerBeforeSigning(withProgress: withProgress)
        model.acceptOffer()
        try await waitUntil { model.awaitingSigning && !model.isLoading }
        XCTAssertEqual(model.signingTargets, [IssuanceCredentialTarget(configurationID: "ExampleCredential")])
        return (model, client)
    }

    private func waitUntil(
        timeoutNanoseconds: UInt64 = 20_000_000_000,
        condition: @escaping @MainActor () -> Bool
    ) async throws {
        let deadline = DispatchTime.now().uptimeNanoseconds + timeoutNanoseconds
        while !condition() {
            guard DispatchTime.now().uptimeNanoseconds < deadline else {
                XCTFail("Timed out waiting for wallet state")
                return
            }
            try await Task.sleep(nanoseconds: 10_000_000)
        }
    }

    private func waitUntilAsync(
        timeoutNanoseconds: UInt64 = 20_000_000_000,
        condition: @escaping () async -> Bool
    ) async throws {
        let deadline = DispatchTime.now().uptimeNanoseconds + timeoutNanoseconds
        while !(await condition()) {
            guard DispatchTime.now().uptimeNanoseconds < deadline else {
                XCTFail("Timed out waiting for wallet client state")
                return
            }
            try await Task.sleep(nanoseconds: 10_000_000)
        }
    }
}

private actor SuspendedUpdate {
    private(set) var count = 0
    private var continuation: CheckedContinuation<Void, Error>?

    func update() async throws {
        count += 1
        try await withCheckedThrowingContinuation { continuation = $0 }
    }

    func complete(_ result: Result<Void, Error> = .success(())) {
        continuation?.resume(with: result)
        continuation = nil
    }
}

private actor TransactionCodeWalletClient: WalletClient {
    private(set) var signingApprovals = 0
    private var nextSigningApprovalFailure: IssuanceFailure?
    private var nextSigningDeliveries: [DeferredCredential]?

    func deferSigningApproval(_ pending: [DeferredCredential]) { nextSigningDeliveries = pending }

    func failNextSigningApproval(_ failure: IssuanceFailure) {
        nextSigningApprovalFailure = failure
    }

    func approveSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome {
        signingApprovals += 1
        if let pending = nextSigningDeliveries {
            nextSigningDeliveries = nil
            return .deferred(sessionID: sessionID, stored: [.init(id: Self.credential.id)], credentials: pending)
        }
        if let failure = nextSigningApprovalFailure {
            nextSigningApprovalFailure = nil
            return .failed(sessionID: sessionID, error: failure, stored: [], deferredCredentials: [])
        }
        credentialIssued = true
        return .stored(sessionID: sessionID, stored: [.init(id: Self.credential.id)])
    }

    private(set) var signingDeclineSessionIDs: [String] = []
    private var nextSigningDecline: Result<IssuanceOutcome, WalletError>?

    func setNextSigningDecline(_ result: Result<IssuanceOutcome, WalletError>) {
        nextSigningDecline = result
    }

    func declineSigning(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome {
        signingDeclineSessionIDs.append(sessionID.rawValue)
        let reply = nextSigningDecline
        nextSigningDecline = nil
        return try reply?.get() ?? .cancelled(sessionID: sessionID)
    }

    private(set) var issuanceContinuationCalls = 0
    private(set) var issuanceStartCalls = 0
    private(set) var presentationPreviewCalls = 0
    private(set) var presentationSubmitCalls = 0
    private(set) var presentationRejectCalls = 0
    private(set) var receivedTxCodes: [String] = []
    private(set) var cancelledIssuanceSessionIDs: [String] = []
    private(set) var discardedPresentationPreviewHandles: [PresentationPreviewHandle] = []
    private(set) var bootstrappedSigningProtections: [WalletDemoSigningProtection] = []
    private(set) var preflightedSigningProtections: [WalletDemoSigningProtection] = []
    private(set) var deleteLocalDataCalls = 0
    private var signingProtectionAvailability: WalletDemoSigningProtectionAvailability = .available
    private var shouldFailNextBootstrap = false
    private var nextReportedSigningProtection: WalletDemoSigningProtection?
    private var credentialIssued = false
    private let issuanceStartDelayNanoseconds: UInt64
    private let transactionCode: IssuanceTransactionCode?
    private var authorizationFailure: WalletError?
    private(set) var lookupAttempts = 0
    private let failFirstLookup: Bool
    private let reviewState: IssuanceReviewState
    private var firstAcceptanceFailure: IssuanceFailure?
    private let batchSize: Int?
    private let failWithProgress: Bool
    private let deferWithProgress: Bool
    private(set) var receivedIssuanceSelections: [[IssuanceCredentialSelection]?] = []
    private(set) var resumedDeferredCredentialIDs: [String] = []
    private let issuanceGrant: IssuanceGrant
    private let startsWithCredential: Bool
    private let presentationPreviewDelayNanoseconds: UInt64
    private let presentationActionDelayNanoseconds: UInt64
    private let storedCredentialIDs: [String]
    private var visibleReceivedIDs: Set<String>? = nil
    private var unreadableID: String?

    init(
        issuanceStartDelayNanoseconds: UInt64 = 0,
        transactionCode: IssuanceTransactionCode? = IssuanceTransactionCode(
            inputMode: "text",
            length: nil,
            descriptionText: "Enter the code from the issuer"
        ),
        issuanceGrant: IssuanceGrant = .preAuthorizedCode,
        authorizationFailure: WalletError? = nil,
        reviewState: IssuanceReviewState = .unavailable,
        failFirstLookup: Bool = false,
        firstAcceptanceFailure: IssuanceFailure? = nil,
        batchSize: Int? = nil,
        failWithProgress: Bool = false,
        deferWithProgress: Bool = false,
        startsWithCredential: Bool = false,
        presentationPreviewDelayNanoseconds: UInt64 = 0,
        presentationActionDelayNanoseconds: UInt64 = 0,
        storedCredentialIDs: [String] = ["credential-1"]
    ) {
        self.issuanceStartDelayNanoseconds = issuanceStartDelayNanoseconds
        self.transactionCode = transactionCode
        self.authorizationFailure = authorizationFailure
        self.reviewState = reviewState
        self.failFirstLookup = failFirstLookup
        self.firstAcceptanceFailure = firstAcceptanceFailure
        self.issuanceGrant = issuanceGrant
        self.batchSize = batchSize
        self.failWithProgress = failWithProgress
        self.deferWithProgress = deferWithProgress
        self.startsWithCredential = startsWithCredential
        self.presentationPreviewDelayNanoseconds = presentationPreviewDelayNanoseconds
        self.presentationActionDelayNanoseconds = presentationActionDelayNanoseconds
        self.storedCredentialIDs = storedCredentialIDs
    }

    private(set) var bootstrapCalls = 0

    func bootstrap(signingProtection: WalletDemoSigningProtection) async throws -> WalletDemoBootstrapResult {
        bootstrapCalls += 1
        bootstrappedSigningProtections.append(signingProtection)
        if shouldFailNextBootstrap {
            shouldFailNextBootstrap = false
            throw TestFailure.bootstrap
        }
        let reportedSigningProtection = nextReportedSigningProtection ?? signingProtection
        nextReportedSigningProtection = nil
        return WalletDemoBootstrapResult(
            keyID: "key-1",
            did: "did:key:test",
            publicJWK: #"{"kty":"OKP","crv":"Ed25519","x":"test"}"#,
            keyUseAuthorizationPolicy: reportedSigningProtection.authorizationPolicy
        )
    }

    func signingProtectionAvailability(
        _ signingProtection: WalletDemoSigningProtection
    ) async throws -> WalletDemoSigningProtectionAvailability {
        preflightedSigningProtections.append(signingProtection)
        return signingProtectionAvailability
    }

    func setSigningProtectionAvailability(_ availability: WalletDemoSigningProtectionAvailability) {
        signingProtectionAvailability = availability
    }

    func failNextBootstrap() {
        shouldFailNextBootstrap = true
    }

    func setNextReportedSigningProtection(_ protection: WalletDemoSigningProtection) {
        nextReportedSigningProtection = protection
    }

    func credentialSummaries() async throws -> [CredentialSummary] {
        if unreadableID != nil { throw WalletError.internalFailure("Storage read unavailable") }
        return try await visibleCredentials().map(CredentialSummary.init)
    }

    func credential(id: String) async throws -> Credential? {
        if unreadableID == id { throw WalletError.internalFailure("Unreadable row") }
        return try await visibleCredentials().first { $0.id == id }
    }

    private func visibleCredentials() async throws -> [Credential] {
        let available = startsWithCredential || credentialIssued ? storedCredentialIDs.map { id in
            Credential(
                id: id,
                format: Self.credential.format,
                credentialDataJSON: Self.credential.credentialDataJSON,
                issuer: Self.credential.issuer,
                subject: Self.credential.subject,
                label: Self.credential.label,
                addedAt: nil
            )
        }.filter { visibleReceivedIDs?.contains($0.id) ?? true } : []
        return available.filter { !deletedCredentialIDs.contains($0.id) }
    }

    func setVisibleReceivedIDs(_ ids: Set<String>) { visibleReceivedIDs = ids }
    func setUnreadableID(_ id: String?) { unreadableID = id }

    private var results: [DeliveryResult] = []
    func setResults(_ results: [DeliveryResult]) { self.results = results }
    func deliveryResults(_ sessionID: IssuanceSessionID) async throws -> [DeliveryResult] {
        sessionID == reviewedOffer.id ? results : []
    }

    private var pendingRead: (@Sendable () async throws -> [DeferredCredential])?

    func setPendingRead(_ read: (@Sendable () async throws -> [DeferredCredential])?) { pendingRead = read }

    private var reportedPending: [DeferredCredential] {
        (failWithProgress || deferWithProgress) && credentialIssued ? [.init(id: .init(rawValue: "pending")!, credentialConfigurationID: "ExampleCredential", intervalSeconds: 5, status: .awaitingIssuer)] : []
    }

    func listDeferredIssuance() async throws -> [DeferredCredential] {
        if let pendingRead { return try await pendingRead() }
        return reportedPending
    }

    private var offerFailure: WalletError?
    func failNextOffer(_ error: WalletError) { offerFailure = error }

    func startIssuance(_ request: IssuanceRequest) async throws -> ReviewedIssuanceOffer {
        issuanceStartCalls += 1
        if let offerFailure {
            self.offerFailure = nil
            throw offerFailure
        }
        if issuanceStartDelayNanoseconds > 0 {
            try? await Task.sleep(nanoseconds: issuanceStartDelayNanoseconds)
        }
        return reviewedOffer
    }

    private var signingReadFails = false
    func failNextSigningRead() { signingReadFails = true }

    func pendingReview(_ id: IssuanceSessionID, retry: IssuanceRetry) async throws -> RestoredIssuanceReview? {
        if signingReadFails {
            signingReadFails = false
            throw WalletError.invalidInput("Session temporarily unavailable")
        }
        guard id == reviewedOffer.id else { return nil }
        return RestoredIssuanceReview(offer: reviewedOffer.offer, copyCounts: ["ExampleCredential": retry == .signing ? 2 : 1])
    }

    private var reviewedOffer: ReviewedIssuanceOffer {
        ReviewedIssuanceOffer(
            id: IssuanceSessionID(rawValue: "transaction-code-session")!,
            offer: IssuanceOfferPreview(
                grant: issuanceGrant,
                issuer: IssuanceIssuerPreview(
                    identifier: "https://issuer.example",
                    metadataProvenance: .unsigned,
                    display: .init(name: "Example Issuer")
                ),
                credentials: [IssuanceCredentialPreview(
                    configurationID: "ExampleCredential",
                    format: "vc+sd-jwt",
                    display: .init(name: "Example credential")
                )],
                transactionCode: transactionCode,
                batchSize: batchSize
            )
        )
    }

    private var offerLookupError: (any Error)?

    func failOfferLookup(with error: any Error) { offerLookupError = error }

    func issuanceReviewState(sessionID: IssuanceSessionID) async throws -> IssuanceReviewState {
        lookupAttempts += 1
        if failFirstLookup && lookupAttempts == 1 {
            throw WalletError.invalidInput("Store unavailable")
        }
        return reviewState
    }

    func beginAuthorizationIssuance(sessionID: IssuanceSessionID, credentials: [IssuanceCredentialSelection]?) async throws -> BrowserIssuanceRequest {
        receivedIssuanceSelections.append(credentials)
        if let offerLookupError { throw offerLookupError }
        if let authorizationFailure {
            self.authorizationFailure = nil
            throw authorizationFailure
        }
        guard let authorizationID = IssuanceAuthorizationID(rawValue: sessionID.rawValue) else {
            throw WalletError.invalidInput("Invalid issuance authorization ID")
        }
        return .init(id: authorizationID, request: IssuanceAuthorization(
            url: URL(string: "https://issuer.example/authorize")!,
            state: "test-state",
            redirectURI: URL(string: "openid://")!,
            pkce: .init(codeChallenge: "test-challenge", codeChallengeMethod: "S256"),
            pushedAuthorizationRequestUsed: false
        ))
    }

    func continuePreAuthorizedIssuance(sessionID: IssuanceSessionID, transactionCode: String?, credentials: [IssuanceCredentialSelection]?) async throws -> IssuanceOutcome {
        if let offerLookupError {
            receivedIssuanceSelections.append(credentials)
            throw offerLookupError
        }
        return try await finishIssuance(sessionID, transactionCode: transactionCode, credentials: credentials)
    }

    func completeAuthorization(_ authorizationID: IssuanceAuthorizationID, callback: URL) async throws -> IssuanceOutcome {
        let id = IssuanceSessionID(rawValue: authorizationID.rawValue)!
        if callback.query?.contains("state=unrelated") == true {
            return .failed(sessionID: id, error: .init(code: .invalidCallback, message: "Unrelated return"),
                           stored: [], deferredCredentials: [])
        }
        return try await finishIssuance(id, transactionCode: nil, credentials: nil)
    }

    func cancelIssuance(sessionID: IssuanceSessionID) async throws -> IssuanceOutcome {
        try Task.checkCancellation()
        cancelledIssuanceSessionIDs.append(sessionID.rawValue)
        return .cancelled(sessionID: sessionID)
    }

    func resumeDeferredIssuance(_ id: DeferredIssuanceID) async throws -> IssuanceOutcome {
        resumedDeferredCredentialIDs.append(id.rawValue)
        if deferWithProgress {
            credentialIssued = true
            return .deferred(sessionID: IssuanceSessionID(rawValue: "session")!, stored: [.init(id: Self.credential.id)],
                credentials: try await listDeferredIssuance())
        }
        return .failed(
            sessionID: nil,
            error: .init(code: .invalidSession, message: "No deferred credential in this test"),
            stored: [], deferredCredentials: []
        )
    }

    func previewPresentation(request: URL) async throws -> PresentationPreviewResult {
        presentationPreviewCalls += 1
        if presentationPreviewDelayNanoseconds > 0 {
            try? await Task.sleep(nanoseconds: presentationPreviewDelayNanoseconds)
        }
        return .ready(
            PresentationPreview(
                previewHandle: try! PresentationPreviewHandle(value: "transaction-code-presentation-preview"),
                request: try PresentationRequest(
                    clientID: "https://verifier.example",
                    requestAuthentication: .unauthenticated,
                    nonce: "nonce-1",
                    responseEncryption: .notRequired,
                    responseURI: URL(string: "https://verifier.example/response")!
                ),
                credentialOptions: [
                    try! PresentationCredentialOption(
                        queryID: "pid", credential: .init(id: Self.credential.id, format: Self.credential.format, issuer: Self.credential.issuer, subject: Self.credential.subject, label: Self.credential.label),
                        disclosures: []
                    )
                ]
            )
        )
    }

    func reviewPresentation(_ handle: PresentationPreviewHandle, selection: PresentationSelection, did: String?) async throws -> DemoPresentationReview {
        let claims = selection.credentials.map { selected in
            PresentationCredentialClaims(queryID: selected.queryID, credentialID: selected.credentialID,
                format: Self.credential.format, claimsJSON: Self.credential.credentialDataJSON, wholeCredential: false,
                locations: [.init(sourcePathJSON: "[]", receivedPathJSON: "[]", sharedBy: [], alwaysCarried: false)])
        }
        return DemoPresentationReview(claims: .init(credentials: claims), statuses: []) { try await self.submit() }
    }

    private func submit() async throws -> PresentationResult {
        presentationSubmitCalls += 1
        if presentationActionDelayNanoseconds > 0 {
            try? await Task.sleep(nanoseconds: presentationActionDelayNanoseconds)
        }
        return .acknowledged(verifierResponseJSON: "{}")
    }

    func rejectPresentation(previewHandle: PresentationPreviewHandle) async throws -> PresentationResult {
        presentationRejectCalls += 1
        return .acknowledged(verifierResponseJSON: "{}")
    }

    func discardPresentationPreview(_ previewHandle: PresentationPreviewHandle) async throws {
        discardedPresentationPreviewHandles.append(previewHandle)
    }

    func deleteCredential(id: String) async throws -> Bool {
        let existed = try await credential(id: id) != nil
        if existed {
            deletedCredentialIDs.insert(id)
        }
        return existed
    }

    func deleteLocalData() async throws {
        deleteLocalDataCalls += 1
        credentialIssued = false
        deletedCredentialIDs.insert(Self.credential.id)
    }

    private func finishIssuance(_ sessionID: IssuanceSessionID, transactionCode: String?, credentials: [IssuanceCredentialSelection]?) async throws -> IssuanceOutcome {
        issuanceContinuationCalls += 1
        receivedIssuanceSelections.append(credentials)
        receivedTxCodes.append(transactionCode ?? "")
        if let failure = firstAcceptanceFailure {
            firstAcceptanceFailure = nil
            credentialIssued = failWithProgress
            return .failed(sessionID: sessionID, error: failure, stored: credentialIssued ? [.init(id: Self.credential.id)] : [], deferredCredentials: reportedPending)
        }
        credentialIssued = true
        deletedCredentialIDs.remove(Self.credential.id)
        if deferWithProgress {
            return .deferred(sessionID: sessionID, stored: [.init(id: Self.credential.id)],
                credentials: try await listDeferredIssuance())
        }
        if failWithProgress {
            return .failed(sessionID: sessionID, error: .init(code: .network, message: "Later target failed",
                targetFailure: .init(target: .init(configurationID: "ExampleCredential", credentialIdentifier: "second"),
                    stage: .request, notAttempted: [.init(configurationID: "OtherCredential"), .init(configurationID: "AnotherCredential")])), stored: [.init(id: Self.credential.id)],
                deferredCredentials: try await listDeferredIssuance())
        }
        return .stored(sessionID: sessionID, stored: storedCredentialIDs.map { .init(id: $0) })
    }

    private var deletedCredentialIDs: Set<String> = []

    private enum TestFailure: Error {
        case bootstrap
    }

    private static let credential = Credential(
        id: "credential-1",
        format: "vc+sd-jwt",
        credentialDataJSON: "{}",
        issuer: "https://issuer.example",
        subject: nil,
        label: "PID",
        addedAt: nil
    )
}
