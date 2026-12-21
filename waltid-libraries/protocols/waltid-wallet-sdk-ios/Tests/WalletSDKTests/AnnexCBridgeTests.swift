#if WALLET_SDK_BRIDGE_FIXTURES && canImport(WalletCore) && os(iOS)
import IdentityDocumentServices
import XCTest
@preconcurrency import WalletCore
@testable import WalletSDK

final class AnnexCBridgeTests: XCTestCase {
    private struct Trust: WalletSDK.ProximityReaderTrustEvaluator {
        let accept: Bool

        func evaluate(_ evidence: WalletSDK.ProximityReaderEvidence) async throws -> WalletSDK.ProximityReaderTrustDecision {
            XCTAssertEqual(evidence.certificateChainDER.count, 1)
            return try WalletSDK.ProximityReaderTrustDecision(
                state: accept ? .trusted : .validButUntrusted,
                certificatePath: .valid,
                displayName: "Test reader"
            )
        }
    }

    func testDeferredPolicyAndAppleReviewAreEnforcedOnTheRawRequest() async throws {
        guard #available(iOS 26.0, *) else { throw XCTSkip("Requires IdentityDocumentServices") }
        WalletCoreRuntime.initializeIfNeeded()
        let peer = AnnexCTestSession()
        let origin = try XCTUnwrap(URL(string: "https://verifier.example"))
        func submit(
            _ policy: WalletSDK.AnnexCReaderPolicy,
            _ raw: String,
            change: (inout ISO18013MobileDocumentRequest) -> Void = { _ in },
            accepted: Bool
        ) async throws {
            let configuration = WalletSDK.WalletConfiguration(annexCReaderPolicy: policy)
            let core = try await peer.openWallet(configuration: configuration.toKMPConfiguration())
            let wallet = WalletSDK.Wallet(bridge: KMPWalletCoreBridge(bridge: WalletSdkBridge(wallet: core)))
            let data = try JSONEncoder().encode(["deviceRequest": raw, "encryptionInfo": peer.encryptionInfo])
            var request = try IdentityDocumentWebPresentmentRawRequestValidator()
                .validateISO18013MobileDocumentRequest(data, origin: origin)
            change(&request)
            let parsed = try WalletSDK.AnnexCParsedRequest(request)
            XCTAssertEqual(parsed.readerCertificateChains.count, raw == peer.signedRequest ? 1 : 0)
            let preview = try await wallet.previewAnnexCPresentation(parsedRequest: parsed, verifiedOrigin: origin.absoluteString)
            XCTAssertEqual(preview.readerTrust, .pendingRawRequest)
            XCTAssertEqual(preview.parsedRequest, parsed)
            let option = try XCTUnwrap(preview.credentialOptions.first)
            XCTAssertEqual(option.disclosures.first?.intentToRetain, parsed.documents[0].intentToRetain["org.iso.18013.5.1"]?["given_name"])
            XCTAssertEqual(preview.credentialRequirements.isEmpty, !parsed.documents[0].mandatory)
            let submission = WalletSDK.AnnexCSubmission(
                preview: preview,
                deviceRequestBase64URL: raw,
                encryptionInfoBase64URL: peer.encryptionInfo,
                selectedCredentialOptions: [option.selection]
            )
            do {
                let response = try await wallet.submitAnnexCPresentation(submission)
                XCTAssertTrue(accepted, "An unapproved request reached signing")
                XCTAssertFalse(response.dataJSON.isEmpty)
            } catch {
                if accepted { throw error }
                XCTAssertTrue(error is WalletSDK.WalletError)
            }
        }
        let trusted = WalletSDK.AnnexCReaderPolicy.requireTrusted(Trust(accept: true))
        try await submit(trusted, peer.signedRequest, accepted: true)
        try await submit(.requireTrusted(Trust(accept: false)), peer.signedRequest, accepted: false)
        try await submit(trusted, peer.anonymousRequest, accepted: false)
        try await submit(.allowUntrusted(), peer.anonymousRequest, accepted: true)
        try await submit(trusted, peer.signedRequest, change: {
            $0.presentmentRequests[0].isMandatory.toggle()
        }, accepted: false)
        try await submit(trusted, peer.signedRequest, change: {
            $0.presentmentRequests[0].documentRequestSets[0].requests[0]
                .namespaces["org.iso.18013.5.1"]!["given_name"]!.isRetaining.toggle()
        }, accepted: false)
    }
}
#endif
