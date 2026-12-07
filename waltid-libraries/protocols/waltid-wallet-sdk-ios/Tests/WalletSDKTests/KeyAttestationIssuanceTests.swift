#if canImport(WalletCore) && os(iOS) && WALLET_SDK_BRIDGE_FIXTURES
import XCTest
@testable import WalletSDK
@preconcurrency import WalletCore

final class KeyAttestationIssuanceTests: XCTestCase {
    private struct Reject: WalletSDK.KeyAttestationProviderResolver {
        func resolve(credentialIssuer: String) async throws -> (any WalletSDK.KeyAttestationProvider)? { nil }
    }

    private func open(_ peer: KeyAttestationTestSession, reject: Bool = false) async throws -> WalletSDK.Wallet {
        WalletCoreRuntime.initializeIfNeeded()
        let config = WalletSDK.WalletConfiguration(issuance: .init(
            walletProvider: .init(baseURL: "https://provider.example", servicePath: "org.demo.wallet-provider",
                                  bearerToken: "provider-token", composition: .key),
            keyAttestationProvider: reject ? Reject() : nil
        ))
        let core = try await peer.openWallet(configuration: config.toKMPConfiguration().issuance)
        return WalletSDK.Wallet(bridge: KMPWalletCoreBridge(bridge: WalletSdkBridge(wallet: core)))
    }

    private func request(_ path: String) throws -> WalletSDK.IssuanceRequest {
        let url = try XCTUnwrap(URL(string: "openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fissuer.example%2F" + path))
        return .init(offer: url, keyID: "holder")
    }

    func testRefusingAnIssuerAfterReopenStopsBeforeTokenAndEnterpriseRequests() async throws {
        let peer = KeyAttestationTestSession()
        let wallet = try await open(peer, reject: true)
        let session = try await wallet.startIssuance(request("offer"))
        try await wallet.close()
        let reopened = try await open(peer, reject: true)
        guard case .preAuthorized(let grant) = try await reopened.resumeIssuance(session.id)?.grant else {
            return XCTFail("Expected a retained offer")
        }
        guard case .failed = try await grant.accept(clientID: "wallet-client") else {
            return XCTFail("The resolver refused this issuer")
        }
        XCTAssertEqual([peer.exchanges, peer.providerCalls, peer.credentialCalls], [0, 0, 0])
        try await reopened.close()
    }

    func testAnonymousProviderAndAcceptedHoldersSurviveCorrectedCode() async throws {
        let peer = KeyAttestationTestSession()
        let wallet = try await open(peer)
        let session = try await wallet.startIssuance(request("retry"))
        guard case .preAuthorized(let grant) = session.grant else { return XCTFail("Expected pre-authorized offer") }
        XCTAssertNotNil(grant.transactionCode)
        XCTAssertNil(session.acceptedCredentials)
        let clientID = grant.requiresClientID() ? "wallet-client" : nil
        guard case .failed(_, let failure, _, _) = try await grant.accept(transactionCode: "wrong", clientID: clientID) else {
            return XCTFail("Expected a rejected code")
        }
        XCTAssertEqual(failure.retry, .offer)
        try await wallet.close()

        let reopened = try await open(peer)
        guard let review = try await reopened.resumeIssuance(session.id),
              case .preAuthorized(let retry) = review.grant else { return XCTFail("Expected retained choices") }
        XCTAssertFalse(retry.requiresClientID())
        let expected = try WalletSDK.IssuanceCredentialSelection(configurationID: "test-credential", holders: .existing([.init(keyID: "holder")]))
        XCTAssertEqual(review.acceptedCredentials, [expected])
        let changed = try WalletSDK.IssuanceCredentialSelection(configurationID: "test-credential", holders: .newKeys(count: 1))
        guard case .failed = try await retry.accept(transactionCode: "0007", credentials: [changed]) else {
            return XCTFail("Expected incompatible key choice to be refused")
        }
        XCTAssertEqual(peer.exchanges, 1)
        guard case .stored(_, let ids) = try await retry.accept(transactionCode: "0007") else {
            return XCTFail("Expected the accepted key to complete issuance")
        }
        XCTAssertEqual(ids.count, 1)
        XCTAssertEqual([peer.exchanges, peer.providerCalls, peer.credentialCalls], [2, 2, 1])
        XCTAssertEqual(peer.unitClientId, "wallet-client")
        XCTAssertNil(peer.tokenClientId)
        XCTAssertNil(peer.proofIssuer)
        try await reopened.close()
    }
}
#endif
