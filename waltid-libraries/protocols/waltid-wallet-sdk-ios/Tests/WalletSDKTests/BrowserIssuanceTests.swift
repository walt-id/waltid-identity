#if canImport(WalletCore) && os(iOS) && WALLET_SDK_BRIDGE_FIXTURES
import XCTest
@testable import WalletSDK
@preconcurrency import WalletCore

final class BrowserIssuanceTests: XCTestCase {
    private func open(_ peer: BrowserIssuer) async throws -> WalletSDK.Wallet {
        WalletCoreRuntime.initializeIfNeeded()
        let core = try await peer.openWallet()
        return WalletSDK.Wallet(bridge: KMPWalletCoreBridge(bridge: WalletSdkBridge(wallet: core)))
    }

    private func request(_ scheme: String = "https") throws -> WalletSDK.IssuanceRequest {
        let url = try XCTUnwrap(URL(string: "openid-credential-offer://?credential_offer_uri=\(scheme)%3A%2F%2Foffers.example%2Foffer"))
        return .init(offer: url, keyID: "holder")
    }

    func testMissingDIDStopsBothGrantsBeforeDispatch() async throws {
        let browser = BrowserIssuer()
        browser.requiresDid = true
        let wallet = try await open(browser)
        let session = try await wallet.startIssuance(request())
        let credential = try XCTUnwrap(session.offer.credentials.first)
        XCTAssertEqual(session.bindingRequirement(for: credential), .did(methods: ["key"]))
        XCTAssertNil(session.bindingRequirement(for: .init(configurationID: "unknown", format: credential.format)))
        guard case .authorizationCode(let grant) = session.grant else { return XCTFail("Expected browser grant") }
        do {
            _ = try await grant.beginAuthorization(using: .init(
                clientID: "client", redirectURI: XCTUnwrap(URL(string: "wallet.example:/callback?tenant=one"))))
            XCTFail("Unexpected browser handoff")
        } catch WalletSDK.WalletError.issuanceBinding(let failure) {
            XCTAssertEqual(failure.reason, .missingDID)
            XCTAssertEqual(failure.selectionIndex, 0)
            XCTAssertEqual(failure.holderIndex, 0)
        }
        XCTAssertEqual(browser.exchanges, 0)
        try await wallet.close()

        let issuer = SigningRecoveryIssuer(issueW3c: true)
        let core = try await issuer.openWallet()
        let other = WalletSDK.Wallet(bridge: KMPWalletCoreBridge(bridge: WalletSdkBridge(wallet: core)))
        let offer = try await other.startIssuance(.init(offer: XCTUnwrap(URL(string: issuer.offer)), keyID: "holder"))
        guard case .preAuthorized(let preAuthorized) = offer.grant,
              case .failed(_, let error, _, _) = try await preAuthorized.accept() else {
            return XCTFail("Expected a correctable holder selection")
        }
        XCTAssertEqual(error.code, .invalidInput)
        XCTAssertEqual(error.retry, .offer)
        XCTAssertNil(error.targetFailure)
        let failure = try XCTUnwrap(error.bindingFailure)
        XCTAssertEqual(failure.reason, .missingDID)
        XCTAssertEqual(failure.selectionIndex, 0)
        XCTAssertEqual(failure.holderIndex, 0)
        let configurationID = try XCTUnwrap(offer.offer.credentials.first).configurationID
        let generated = try IssuanceCredentialSelection(configurationID: configurationID, holders: .newKeys(count: 1))
        guard case .failed(_, let rejected, _, _) = try await preAuthorized.accept(credentials: [generated]) else {
            return XCTFail("Expected a selection-wide rejection before generating a key")
        }
        let choice = try XCTUnwrap(rejected.bindingFailure)
        XCTAssertEqual(choice.reason, .missingDID)
        XCTAssertEqual(choice.selectionIndex, 0)
        XCTAssertNil(choice.holderIndex)
        XCTAssertEqual(issuer.exchanges, 0)
        try await other.close()
    }

    private func authorize(_ wallet: WalletSDK.Wallet, dedicated: String? = nil) async throws -> WalletSDK.PendingIssuanceAuthorization {
        let session = try await wallet.startIssuance(request())
        guard case .authorizationCode(let grant) = session.grant else { throw WalletSDK.WalletError.invalidInput("Expected browser offer") }
        let path = dedicated == nil ? "callback" : "second"
        return try await grant.beginAuthorization(using: .init(
            clientID: "client", redirectURI: XCTUnwrap(URL(string: "wallet.example:/\(path)?tenant=one")),
            dedicatedAuthorizationServer: dedicated
        ))
    }

    private func callback(_ auth: WalletSDK.PendingIssuanceAuthorization, _ response: String) throws -> URL {
        try XCTUnwrap(URL(string: "\(auth.request.redirectURI.absoluteString)&state=\(auth.request.state)&\(response)"))
    }

    func testRefusesHTTPBeforeFetchingTheOfferOrSendingAnAccessToken() async throws {
        let peer = BrowserIssuer()
        let wallet = try await open(peer)
        for scheme in ["http", "https"] {
            peer.unsafeField = scheme == "https" ? "credential" : nil
            let offer = try request(scheme)
            do {
                _ = try await wallet.startIssuance(offer)
                XCTFail("Expected unsafe discovery to fail")
            } catch { }
        }
        XCTAssertEqual([peer.insecureCalls, peer.exchanges], [0, 0])
        try await wallet.close()
    }

    func testSharedAndDedicatedRedirectChecksSurviveReopening() async throws {
        let peer = BrowserIssuer()
        let wallet = try await open(peer)
        let shared = try await authorize(wallet)
        let issuer = peer.server
        peer.server = "https://another.example"
        let second = try await authorize(wallet)
        let identified = try await authorize(wallet, dedicated: peer.server)
        peer.advertisesIssuer = false
        let dedicated = try await authorize(wallet, dedicated: peer.server)
        try await wallet.close()
        let resumed = try await open(peer)
        let valid = try callback(shared, "code=ok&iss=\(issuer)&session_state=extra")
        let other = try callback(second, "code=ok&iss=\(peer.server)")
        let unrelated = try await open(BrowserIssuer())
        guard case .failed(_, let wrongWallet, _, _) = try await unrelated.completeAuthorization(shared.id, callback: valid) else {
            return XCTFail("Another wallet cannot own the exchange")
        }
        XCTAssertEqual(wrongWallet.code, .invalidSession)
        try await unrelated.close()
        for url in [try callback(shared, "error=access_denied"), try callback(shared, "code=ok&iss=\(peer.server)"),
                    other, try callback(shared, "code=ok&iss=\(issuer)&state=other")] {
            guard case .failed(_, let error, _, _) = try await resumed.completeAuthorization(shared.id, callback: url) else {
                return XCTFail("An unrelated callback must not consume the authorization")
            }
            XCTAssertEqual(error.code, .invalidCallback)
        }
        XCTAssertEqual(peer.exchanges, 0)
        guard case .failed(_, let missingIssuer, _, _) = try await resumed.completeAuthorization(
            identified.id, callback: callback(identified, "error=access_denied")
        ) else { return XCTFail("The advertised issuer is required even on a dedicated redirect") }
        XCTAssertEqual(missingIssuer.code, .invalidCallback)
        guard case .cancelled = try await resumed.completeAuthorization(
            identified.id, callback: callback(identified, "error=access_denied&iss=\(peer.server)")
        ) else { return XCTFail("The corrected denial must still be accepted") }
        guard case .cancelled = try await resumed.completeAuthorization(dedicated.id, callback: callback(dedicated, "error=access_denied")) else {
            return XCTFail("Expected the dedicated redirect to accept the denial without iss")
        }
        guard case .deferred = try await resumed.completeAuthorization(shared.id, callback: valid) else {
            return XCTFail("Expected the correct shared callback to complete the exchange")
        }
        guard case .deferred = try await resumed.completeAuthorization(second.id, callback: other) else {
            return XCTFail("Expected the second shared callback to complete independently")
        }
        guard case .failed(_, let replay, _, _) = try await resumed.completeAuthorization(shared.id, callback: valid) else {
            return XCTFail("The same code must not be exchanged twice")
        }
        XCTAssertEqual(replay.code, .invalidSession)
        XCTAssertEqual([peer.exchanges, peer.deliveries], [2, 2])
        try await resumed.close()
    }
}
#endif
