#if canImport(WalletCore) && os(iOS) && WALLET_SDK_BRIDGE_FIXTURES
import XCTest
@testable import WalletSDK
@preconcurrency import WalletCore

final class SigningRecoveryTests: XCTestCase {
    private func open(_ issuer: SigningRecoveryIssuer) async throws -> WalletSDK.Wallet {
        WalletCoreRuntime.initializeIfNeeded()
        let core = try await issuer.openWallet()
        return WalletSDK.Wallet(bridge: KMPWalletCoreBridge(bridge: WalletSdkBridge(wallet: core)))
    }

    func testClosedWalletReportsTypedFailureThroughTheBridge() async throws {
        let wallet = try await open(SigningRecoveryIssuer())
        try await wallet.close()
        do {
            _ = try await wallet.credentialSummaries()
            XCTFail("A closed wallet must reject new reads")
        } catch let error as WalletSDK.WalletError {
            XCTAssertEqual(error, .walletClosed)
        }
    }

    func testUnknownDeliveryHasNoOfferSessionID() async throws {
        let issuer = SigningRecoveryIssuer()
        let wallet = try await open(issuer)
        let delivery = try XCTUnwrap(DeferredIssuanceID(rawValue: "unknown-delivery"))
        guard case .failed(let session, let failure, _, _) = try await wallet.resumeDeferredIssuance(delivery) else {
            return XCTFail("Expected an unknown delivery")
        }
        XCTAssertNil(session)
        XCTAssertEqual(failure.code, .invalidSession)
        XCTAssertEqual(issuer.exchanges, 0)
        try await wallet.close()
    }

    func testOfferDiscoveryFailuresKeepPrivateInputOutOfSwift() async throws {
        let issuer = SigningRecoveryIssuer()
        let wallet = try await open(issuer)
        for path in ["fetch", "reject", "malformed"] {
            let url = try XCTUnwrap(URL(string: issuer.offer + "-private-" + path))
            do {
                _ = try await wallet.startIssuance(.init(offer: url, keyID: "holder"))
                XCTFail("Expected offer discovery to fail")
            } catch let failure as WalletSDK.WalletError {
                switch (path, failure) {
                case ("fetch", .network), ("reject", .remoteResponse), ("malformed", .invalidInput): break
                default: XCTFail("Unexpected discovery category for \(path)")
                }
                XCTAssertFalse(failure.localizedDescription.contains("private-"))
                XCTAssertFalse(String(reflecting: failure).contains("private-"))
            }
        }
        let retained = try await issuer.hasRetainedSessions()
        XCTAssertFalse(retained.boolValue)
        XCTAssertEqual(issuer.exchanges, 0)
        try await wallet.close()
    }

    func testInterruptedDiscoveryThrowsCancellationAndDecliningARetainedOfferReturnsAnOutcome() async throws {
        for step in ["fetch", "decode"] {
            let issuer = SigningRecoveryIssuer()
            let wallet = try await open(issuer)
            let url = try XCTUnwrap(URL(string: issuer.offer + "-pause-" + step))
            let discovery = Task { try await wallet.startIssuance(.init(offer: url, keyID: "holder")) }
            let paused = try await issuer.awaitPause()
            discovery.cancel()
            XCTAssertTrue(paused.boolValue)
            do {
                _ = try await discovery.value
                XCTFail("Expected task cancellation")
            } catch is CancellationError {}
            let retained = try await issuer.hasRetainedSessions()
            XCTAssertFalse(retained.boolValue)

            let offer = try await wallet.startIssuance(.init(offer: XCTUnwrap(URL(string: issuer.offer)), keyID: "holder"))
            let outcome = try await wallet.cancelIssuance(sessionID: offer.id)
            XCTAssertEqual(outcome, .cancelled(sessionID: offer.id))
            XCTAssertEqual(issuer.exchanges, 0)
            try await wallet.close()
        }
    }

    func testCancellationDuringRegistrationLeavesAReadableResultAfterReopening() async throws {
        let issuer = SigningRecoveryIssuer()
        issuer.pauseAfterStorage = true
        let wallet = try await open(issuer)
        let offer = try await wallet.startIssuance(.init(offer: XCTUnwrap(URL(string: issuer.offer)), keyID: "holder"))
        guard case .preAuthorized(let grant) = offer.grant,
              case .failed(_, let failure, _, _) = try await grant.accept(), failure.retry == .signing
        else { return XCTFail("Expected the first signing prompt to be dismissed") }
        let call = Task { try await wallet.retryIssuanceSigning(sessionID: offer.id) }
        let paused = try await issuer.awaitPause()
        call.cancel()
        XCTAssertTrue(paused.boolValue)
        do {
            _ = try await call.value
            XCTFail("Expected cancellation during registration")
        } catch is CancellationError { }
        try await wallet.close()

        let reopened = try await open(issuer)
        let receipts = try await reopened.recentIssuanceResults(sessionID: offer.id)
        let cards = try await reopened.credentials()
        XCTAssertEqual(receipts.count, 1)
        let receipt = try XCTUnwrap(receipts.first)
        XCTAssertNil(receipt.deliveryID)
        XCTAssertEqual(receipt.stage, .storage)
        XCTAssertEqual(receipt.status, .stored)
        XCTAssertTrue(receipt.pendingDeliveryIDs.isEmpty)
        XCTAssertEqual(cards.count, 1)
        XCTAssertEqual(receipt.storedCredentialIDs, cards.map(\.id))
        XCTAssertEqual([issuer.exchanges, issuer.prompts, issuer.signatures, issuer.deliveries], [1, 2, 1, 1])
        try await reopened.close()
    }

    func testFreshApprovalAfterReopenStoresExactlyOnce() async throws {
        let issuer = SigningRecoveryIssuer()
        let wallet = try await open(issuer)
        let offer = try await wallet.startIssuance(.init(offer: XCTUnwrap(URL(string: issuer.offer)), keyID: "holder"))
        guard case .preAuthorized(let grant) = offer.grant else { return XCTFail("Expected pre-authorized offer") }
        guard case .failed(_, let failure, let committed, let pending) = try await grant.accept()
        else { return XCTFail("Expected signing dismissal") }
        XCTAssertEqual(failure.retry, .signing)
        XCTAssertTrue(committed.isEmpty && pending.isEmpty)
        XCTAssertEqual([issuer.exchanges, issuer.prompts, issuer.signatures, issuer.deliveries], [1, 1, 0, 0])
        try await wallet.close()

        let reopened = try await open(issuer)
        let review = try await reopened.pendingIssuanceSigning(offer.id)
        XCTAssertEqual(review?.offer, offer.offer)
        XCTAssertEqual(review?.remaining.map(\.copies), [1])
        guard case .stored(_, let saved) = try await reopened.retryIssuanceSigning(sessionID: offer.id)
        else { return XCTFail("Expected the retained signing grant to finish") }
        let credentials = try await reopened.credentials()
        XCTAssertEqual(saved.count, 1)
        XCTAssertEqual(saved.map(\.id), credentials.map(\.id))
        XCTAssertEqual(saved.first?.target, review?.remaining.first?.target)
        guard case .failed(_, let used, _, _) = try await reopened.retryIssuanceSigning(sessionID: offer.id) else { return XCTFail("Approval was reused") }
        XCTAssertEqual(used.code, .invalidSession)
        XCTAssertEqual([issuer.exchanges, issuer.prompts, issuer.signatures, issuer.deliveries], [1, 2, 1, 1])
        try await reopened.close()
    }
}
#endif
