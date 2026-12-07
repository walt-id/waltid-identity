#if canImport(WalletCore) && os(iOS)
import XCTest
@preconcurrency import WalletCore
@testable import WalletSDK

final class PresentationBridgeContractTests: XCTestCase {
    func testMdocRetentionPreservesBothStatementsAndOmission() throws {
        let intents: [Bool?] = [true, false, nil]
        let locations = intents.enumerated().map { index, intent in
            let path = #"["namespace","element\#(index)"]"#
            return WalletCore.PresentationClaimLocation(
                sourcePathJson: path, receivedPathJson: path, sharedBy: [], alwaysCarried: false, isBinary: false,
                intentToRetain: intent.map { KotlinBoolean(bool: $0) })
        }
        let review = WalletCore.ReviewedPresentationClaims(
            credentials: [.init(queryId: "identity", credentialId: "card", format: "mso_mdoc",
                                claimsJson: #"{"namespace":{"element0":1,"element1":2,"element2":3}}"#,
                                wholeCredential: false, locations: locations)],
            idTokenSubject: nil).toSwiftClaims()
        XCTAssertEqual(try XCTUnwrap(review.credentials.first).locations.map(\.intentToRetain), intents)
    }

    func testReportableErrorPreservesTheDestinationOrDiscardsTheUnusablePreview() async throws {
        func invalid(_ address: String) -> WalletCore.PresentationPreviewResultInvalid {
            .init(previewHandle: .init(value: "report"),
                  request: .init(clientId: "verifier",
                                 requestAuthentication: WalletCore.PresentationRequestAuthenticationUnauthenticated.shared,
                                 responseEncryption: WalletCore.PresentationResponseEncryptionRequired(
                                    keyManagementAlgorithm: "ECDH-ES", contentEncryptionAlgorithm: "A256GCM",
                                    verifierKeyId: "reply", verifierKeyThumbprint: "thumbprint"),
                                 verifierMetadata: nil, responseUri: address, state: nil, nonce: nil),
                  errorCode: .invalidRequest, message: "Missing nonce")
        }
        var discarded: [String] = []
        let destination = "https://verifier.example/report/path%2Fpart?state=a%2Bb"
        let result = try await invalid(destination).toSwiftPreviewResult { discarded.append($0.value) }
        guard case let .invalid(error) = result else { return XCTFail("Expected a reportable request") }
        XCTAssertEqual(error.request.responseURI.absoluteString, destination)
        XCTAssertEqual(error.request.responseEncryption, .required(.init(
            keyManagementAlgorithm: "ECDH-ES", contentEncryptionAlgorithm: "A256GCM",
            verifierKeyID: "reply", verifierKeyThumbprint: "thumbprint")))
        XCTAssertTrue(discarded.isEmpty)

        let rewritten = "https://verifier.example/with space"
        do {
            _ = try await invalid(rewritten).toSwiftPreviewResult { discarded.append($0.value) }
            XCTFail("An address Foundation rejects or escapes must not reach consent")
        } catch WalletSDK.WalletError.invalidInput {}
        XCTAssertEqual(discarded, ["report"])
        XCTAssertThrowsError(try WalletCore.PresentationResultPreparedOpenUrl(url: rewritten).toSwiftPresentationResult())
    }

    #if WALLET_SDK_BRIDGE_FIXTURES
    func testSwiftReviewMatchesTheIdentityInThePreparedRedirect() async throws {
        WalletCoreRuntime.initializeIfNeeded()
        let issuer = SigningRecoveryIssuer()
        let core = try await issuer.openWallet()
        let wallet = WalletSDK.Wallet(bridge: KMPWalletCoreBridge(bridge: WalletSdkBridge(wallet: core)))
        let offer = try await wallet.startIssuance(.init(offer: XCTUnwrap(URL(string: issuer.offer)), keyID: "holder"))
        guard case .preAuthorized(let grant) = offer.grant else { return XCTFail("Expected pre-authorization") }
        // This issuer dismisses the first signing prompt.
        guard case .failed(_, let failure, _, _) = try await grant.accept(), failure.retry == .signing,
              case .stored = try await wallet.retryIssuanceSigning(sessionID: offer.id) else {
            return XCTFail("Expected the fixture credential")
        }
        let credentials = try await wallet.credentials()
        let did = try XCTUnwrap(credentials.first?.subject)
        let destination = "https://verifier.example/callback?session=a%2Fb"
        for syntax in ["did:key", "urn:ietf:params:oauth:jwk-thumbprint", nil] {
            var request = URLComponents(string: "openid4vp://authorize")!
            request.queryItems = [
                .init(name: "client_id", value: "redirect_uri:\(destination)"),
                .init(name: "response_type", value: syntax == nil ? "vp_token" : "vp_token id_token"),
                .init(name: "response_mode", value: "fragment"),
                .init(name: "nonce", value: UUID().uuidString),
                .init(name: "dcql_query", value: #"{"credentials":[{"id":"identity","format":"jwt_vc_json","meta":{}}]}"#),
            ]
            if let syntax {
                request.queryItems?.append(.init(name: "scope", value: "openid"))
                request.queryItems?.append(.init(name: "id_token_type", value: "subject_signed"))
                request.queryItems?.append(.init(name: "client_metadata",
                    value: #"{"subject_syntax_types_supported":["\#(syntax)"],"id_token_signed_response_alg":"ES256"}"#))
            }
            guard case .ready(let preview) = try await wallet.previewPresentation(request: XCTUnwrap(request.url)) else {
                return XCTFail("Expected a reviewable request")
            }
            XCTAssertEqual(preview.request.responseURI.absoluteString, destination)
            let signatures = issuer.signatures
            let review = try await wallet.reviewPresentation(previewHandle: preview.previewHandle,
                selection: .init(credentials: preview.credentialOptions.map(\.selection)), did: did)
            XCTAssertEqual(issuer.signatures, signatures)
            XCTAssertEqual(review.claims.credentials.map(\.credentialID), credentials.map(\.id))
            guard case .prepared(.openURL(let url)) = try await wallet.submitPresentation(review) else {
                return XCTFail("Expected a prepared redirect")
            }
            XCTAssertTrue(url.absoluteString.hasPrefix(destination + "#"))
            var fields = URLComponents()
            fields.percentEncodedQuery = URLComponents(url: url, resolvingAgainstBaseURL: false)?.percentEncodedFragment
            XCTAssertNotNil(fields.queryItems?.first { $0.name == "vp_token" }?.value)
            let token = fields.queryItems?.first { $0.name == "id_token" }?.value
            guard let syntax else {
                XCTAssertNil(review.claims.idTokenSubject)
                XCTAssertNil(token)
                continue
            }
            let parts = try XCTUnwrap(token).components(separatedBy: ".")
            guard parts.count == 3 else { return XCTFail("Expected a compact ID token") }
            func json(_ part: String) throws -> [String: Any] {
                let data = try XCTUnwrap(Data(base64URLEncoded: part))
                return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
            }
            let payload = try json(parts[1])
            let subject = try XCTUnwrap(payload["sub"] as? String)
            XCTAssertEqual(payload["iss"] as? String, subject)
            let identity = try XCTUnwrap(review.claims.idTokenSubject)
            XCTAssertFalse(String(reflecting: identity).contains(subject))
            if syntax == "did:key" {
                XCTAssertEqual(subject, did)
                let keyID = try XCTUnwrap(json(parts[0])["kid"] as? String)
                XCTAssertEqual(identity, .did(subject: did, keyID: keyID))
            } else {
                guard case let .jwkThumbprint(identifier, publicJWK) = identity else {
                    return XCTFail("Expected a key thumbprint and public JWK")
                }
                XCTAssertEqual(identifier, subject)
                let key = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(publicJWK.utf8)) as? NSDictionary)
                XCTAssertEqual(payload["sub_jwk"] as? NSDictionary, key)
            }
        }
        try await wallet.close()
    }
    #endif
}
#endif
