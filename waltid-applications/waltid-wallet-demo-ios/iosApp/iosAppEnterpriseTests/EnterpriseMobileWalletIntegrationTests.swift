import XCTest
@testable import iosApp
import TestHelpers
import WalletSDK

final class EnterpriseMobileWalletIntegrationTests: XCTestCase {

    private let verifierPollingTimeout: TimeInterval = 90
    private let fixtureBaseURL = URL(
        string: ProcessInfo.processInfo.environment["ENTERPRISE_MOBILE_FIXTURE_BASE_URL"] ?? "http://localhost:33335"
    )!

    func testClientAttestationChallengesForBothGrantsAcrossWalletRecreation() async throws {
        let fixture = makeFixture()
        for mode in ["endpoint", "response"] {
            for authorized in [false, true] {
                let scenarioID = "enterprise-mdl-challenge-\(mode)" + (authorized ? "-authorized" : "")
                let scenario = try await enterpriseScenario(fixture: fixture, scenarioID: scenarioID)
                let walletID = "ios-challenge-\(UUID().uuidString)"
                var expectedIDs = Set<String>()
                for _ in 0..<2 {
                    let offer = try await fixture.createOffer(scenario: scenario, platform: .ios)
                    let wallet = try await makeWallet(walletId: walletID, attestation: offer.attestation)
                    _ = try await initializeSigningIdentity(wallet)
                    let redirect = URL(string: "walbatchtest://callback")!
                    let session = try await wallet.startIssuance(IssuanceRequest(
                        offer: try XCTUnwrap(URL(string: offer.offerUrl))
                    ))
                    let outcome: IssuanceOutcome
                    if authorized {
                        guard case .authorizationCode(let grant) = session.grant else {
                            throw WalletError.invalidInput("Unexpected grant for this test offer")
                        }
                        let authorization = try await grant.beginAuthorization(using: .init(clientID: "wallet-client", redirectURI: redirect))
                        XCTAssertTrue(authorization.request.pushedAuthorizationRequestUsed)
                        // Recreate the Swift facade and real KMP wallet before code exchange.
                        let reopened = try await makeWallet(walletId: walletID, attestation: offer.attestation)
                        _ = try await initializeSigningIdentity(reopened)
                        let callback = try await followChallengeAuthorization(authorization.request.url, redirect: redirect)
                        outcome = try await reopened.completeAuthorization(authorization.id, callback: callback)
                    } else {
                        guard case .preAuthorized(let grant) = session.grant else {
                            throw WalletError.invalidInput("Unexpected grant for this test offer")
                        }
                        outcome = try await grant.accept(transactionCode: offer.txCode, clientID: "wallet-client")
                    }
                    guard case let .stored(_, issued) = outcome else {
                        return XCTFail("Challenge issuance failed for \(scenarioID): \(outcome)")
                    }
                    let credentialIDs = issued.map(\.id)
                    XCTAssertEqual(credentialIDs.count, 1)
                    let reopened = try await makeWallet(walletId: walletID, attestation: offer.attestation)
                    let stored = try await reopened.credentials()
                    expectedIDs.formUnion(credentialIDs)
                    XCTAssertEqual(expectedIDs, Set(stored.map { $0.id }))
                    let trace = try await fixture.challengeTrace(id: XCTUnwrap(offer.challengeTraceID))
                    XCTAssertEqual(trace["verified"], 1, "Actual issuer challenge exchange: \(trace)")
                }
                await clearTestData(walletId: walletID)
            }
        }
    }

    private func followChallengeAuthorization(_ start: URL, redirect: URL) async throws -> URL {
        let transport = URLSession(configuration: .ephemeral, delegate: ChallengeRedirectDelegate(), delegateQueue: nil)
        defer { transport.invalidateAndCancel() }
        var next = start
        for _ in 0..<8 {
            if next.absoluteString.hasPrefix(redirect.absoluteString + "?") { return next }
            let (_, response) = try await transport.data(from: next)
            let http = try XCTUnwrap(response as? HTTPURLResponse)
            XCTAssertTrue([302, 303].contains(http.statusCode))
            next = try XCTUnwrap(URL(string: XCTUnwrap(http.value(forHTTPHeaderField: "Location")), relativeTo: next))
        }
        throw EnterpriseIssuanceError.unexpectedOutcome
    }

    func testReceiveEnterpriseMdlFromEnterpriseIssuer2() async throws {
        try await receiveCredentialFromEnterpriseIssuer2(scenarioID: "enterprise-mdl")
    }

    func testReceiveEnterpriseMdlWithClientAttestationFromEnterpriseIssuer2() async throws {
        try await receiveCredentialFromEnterpriseIssuer2(scenarioID: "enterprise-mdl-client-attestation")
    }

    func testReceiveAndPresentEnterpriseMdlIssuer2Verifier2Flow() async throws {
        try await receiveAndPresentEnterpriseCredential(scenarioID: "enterprise-mdl")
    }

    func testReceiveAndPresentEnterpriseMdlWithClientAttestationIssuer2Verifier2Flow() async throws {
        try await receiveAndPresentEnterpriseCredential(scenarioID: "enterprise-mdl-client-attestation")
    }

    func testEnterpriseCredentialPersistsAcrossControllerRecreation() async throws {
        let fixture = makeFixture()
        let selectedScenario = try await enterpriseScenario(fixture: fixture, scenarioID: "enterprise-mdl")
        let offer = try await fixture.createOffer(scenario: selectedScenario, platform: .ios)
        let walletId = "ios-enterprise-persist-\(selectedScenario.id)-\(UUID().uuidString)"
        await clearTestData(walletId: walletId)

        let wallet1 = try await makeWallet(walletId: walletId, attestation: offer.attestation)
        let bootstrapResult = try await initializeSigningIdentity(wallet1)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveCredential(wallet: wallet1, offerURL: offerURL, transactionCode: offer.txCode)
        XCTAssertFalse(credentialIDs.isEmpty, "Should receive \(selectedScenario.displayName)")

        let wallet2 = try await makeWallet(walletId: walletId, attestation: offer.attestation)
        _ = try await initializeSigningIdentity(wallet2)
        let credentials = try await wallet2.credentials()
        XCTAssertFalse(credentials.isEmpty, "Enterprise credential should persist across controller recreation")

        let session = try await fixture.createVerifierSession(scenario: selectedScenario, platform: .ios)
        let presentationURL = try XCTUnwrap(URL(string: session.authorizationRequestUri))
        guard case let .ready(preview) = try await wallet2.previewPresentation(request: presentationURL) else {
            return XCTFail("Expected a presentation preview for the issued credential")
        }
        let selection = try XCTUnwrap(preview.credentialOptions.first { credentialIDs.contains($0.credential.id) }).selection
        let review = try await wallet2.reviewPresentation(
            previewHandle: preview.previewHandle,
            selection: .init(credentials: [selection]),
            did: bootstrapResult.did
        )
        let presentResult = try await wallet2.submitPresentation(review)
        assertTransmittedSuccess(
            presentResult,
            "Should present persisted Enterprise credential for \(selectedScenario.displayName). Credentials: \(credentials), Result: \(presentResult)"
        )
        try await fixture.waitForVerifierSuccess(sessionID: session.sessionID, timeoutSeconds: verifierPollingTimeout)
        let issued = try await wallet2.historyPage(type: "CredentialIssuance").entries
        XCTAssertEqual(issued.count, 1)
        let issuance = try await wallet2.historyEntry(id: XCTUnwrap(issued.first).id)
        XCTAssertEqual(Set(try XCTUnwrap(issuance).entry.links.credentialIDs), Set(credentialIDs))
        let shared = try await wallet2.historyPage(type: "Presentation").entries
        XCTAssertEqual(shared.count, 1)
        XCTAssertEqual(shared.first?.id, preview.previewHandle.historyEntryID)
        XCTAssertEqual(shared.first?.outcome, .completed)
        let presentation = try await wallet2.historyEntry(id: XCTUnwrap(shared.first).id)
        XCTAssertFalse(try XCTUnwrap(presentation?.entry.facts).disclosed.isEmpty)
    }

    func testBatchHolderBindingsPresentEachCopyAfterWalletRecreation() async throws {
        let fixture = makeFixture()
        let scenario = try await enterpriseScenario(fixture: fixture, scenarioID: "enterprise-mdl")
        let offer = try await fixture.createOffer(scenario: scenario, platform: .ios)
        let walletID = "ios-enterprise-batch-\(UUID().uuidString)"
        let wallet = try await makeWallet(walletId: walletID, attestation: nil)
        _ = try await initializeSigningIdentity(wallet)
        let session = try await wallet.startIssuance(
            IssuanceRequest(
                offer: try XCTUnwrap(URL(string: offer.offerUrl))
            )
        )
        XCTAssertGreaterThanOrEqual(try XCTUnwrap(session.offer.batchSize), 2)
        guard case .preAuthorized(let grant) = session.grant else {
            throw WalletError.invalidInput("Unexpected grant for this test offer")
        }
        let outcome = try await grant.accept(credentials: [.init(configurationID: try XCTUnwrap(session.offer.credentials.first).configurationID,
                                holders: .newKeys(count: 2))], clientID: "eudiw-abca")
        guard case let .stored(_, issued) = outcome else {
            return XCTFail("Expected two stored credentials, got \(outcome)")
        }
        let credentialIDs = issued.map(\.id)
        XCTAssertEqual(Set(credentialIDs).count, 2)

        let reopened = try await makeWallet(walletId: walletID, attestation: nil)
        _ = try await initializeSigningIdentity(reopened)
        let stored = try await reopened.credentials()
        XCTAssertEqual(Set(stored.map(\.id)), Set(credentialIDs))
        for credentialID in credentialIDs {
            let verification = try await fixture.createVerifierSession(scenario: scenario, platform: .ios)
            let previewResult = try await reopened.previewPresentation(
                request: try XCTUnwrap(URL(string: verification.authorizationRequestUri))
            )
            guard case let .ready(preview) = previewResult else {
                return XCTFail("Expected a presentation preview")
            }
            let option = try XCTUnwrap(preview.credentialOptions.first { $0.credential.id == credentialID })
            // No holder-key override: the reopened wallet must use each credential's persisted binding.
            let review = try await reopened.reviewPresentation(
                previewHandle: preview.previewHandle,
                selection: .init(credentials: [option.selection])
            )
            let result = try await reopened.submitPresentation(review)
            assertTransmittedSuccess(result, "Presentation failed for a stored batch copy")
            try await fixture.waitForVerifierSuccess(sessionID: verification.sessionID, timeoutSeconds: verifierPollingTimeout)
        }
    }

    private func makeFixture() -> EnterpriseMobileFixture {
        EnterpriseMobileFixture(baseURL: fixtureBaseURL)
    }

    /// Interactive physical-device check: cancel the second holder's system signing prompt.
    func testBatchSigningCancellationStoresNoCredential() async throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["WALLET_BATCH_SIGNING_CANCELLATION"] == "1",
                          "Requires a physical device and an operator cancelling the signing prompt")
        let fixture = makeFixture()
        let scenario = try await enterpriseScenario(fixture: fixture, scenarioID: "enterprise-mdl")
        let offer = try await fixture.createOffer(scenario: scenario, platform: .ios)
        let walletID = "ios-enterprise-batch-cancel-\(UUID().uuidString)"
        let wallet = try await makeWallet(walletId: walletID, attestation: nil)
        _ = try await initializeSigningIdentity(wallet)
        let session = try await wallet.startIssuance(
            IssuanceRequest(
                offer: try XCTUnwrap(URL(string: offer.offerUrl))
            )
        )
        let first = try await wallet.createIssuanceHolderKeys(count: 1, policy: .explicit(.none))
        let second = try await wallet.createIssuanceHolderKeys(count: 1, policy: .explicit(.deviceCredential(timeoutSeconds: 0)))
        guard case .preAuthorized(let grant) = session.grant else {
            throw WalletError.invalidInput("Unexpected grant for this test offer")
        }
        let outcome = try await grant.accept(credentials: [.init(configurationID: try XCTUnwrap(session.offer.credentials.first).configurationID,
                                holders: .existing(first + second))], clientID: "eudiw-abca")
        guard case let .failed(_, failure, storedIDs, deferred) = outcome else {
            return XCTFail("Expected a signing failure after operator cancellation, got \(outcome)")
        }
        XCTAssertEqual(failure.code, .crypto)
        XCTAssertTrue(storedIDs.isEmpty)
        XCTAssertTrue(deferred.isEmpty)
        let reopened = try await makeWallet(walletId: walletID, attestation: nil)
        let stored = try await reopened.credentials()
        XCTAssertTrue(stored.isEmpty, "Cancelling one proof must not store a partial copy collection")
    }

    private func receiveCredential(
        wallet: Wallet,
        offerURL: URL,
        transactionCode: String?
    ) async throws -> [String] {
        let session = try await wallet.startIssuance(
            IssuanceRequest(
                offer: offerURL
            )
        )
        guard case .preAuthorized(let grant) = session.grant else {
            throw WalletError.invalidInput("Unexpected grant for this test offer")
        }
        let outcome = try await grant.accept(transactionCode: transactionCode, clientID: "eudiw-abca")
        guard case let .stored(_, issued) = outcome else {
            if case let .failed(_, failure, _, _) = outcome {
                XCTFail("Issuance failed [\(failure.code)]: \(failure.message)")
            }
            throw EnterpriseIssuanceError.unexpectedOutcome
        }
        return issued.map(\.id)
    }

    private func makeWallet(
        walletId: String,
        attestation: EnterpriseMobileAttestation?
    ) async throws -> Wallet {
        let host = try XCTUnwrap(fixtureBaseURL.host)
        return try await Wallet(
            configuration: WalletConfiguration(
                walletID: walletId,
                keyAuthorization: .init(policy: .none),
                issuance: .init(
                    attestation: attestation.map {
                        WalletAttestationConfiguration(
                            baseURL: $0.baseUrl,
                            attesterPath: $0.attesterPath,
                            bearerToken: $0.bearerToken,
                            hostHeader: $0.hostHeader
                        )
                    },
                    developmentHttpOrigins: Set([33334, 33336, 33337].map { "http://\(host):\($0)" })
                )
            )
        )
    }

    private func clearTestData(walletId: String) async {
        let fileManager = FileManager.default
        if let appSupport = fileManager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first {
            let databaseDirectories = [
                appSupport,
                appSupport.appendingPathComponent("databases", isDirectory: true),
            ]
            let dbFiles = [
                "wallet-\(walletId).db",
                "wallet-\(walletId).db-shm",
                "wallet-\(walletId).db-wal",
            ]
            for directory in databaseDirectories {
                for dbFile in dbFiles {
                    try? fileManager.removeItem(at: directory.appendingPathComponent(dbFile))
                }
            }
        }
    }

    private func receiveCredentialFromEnterpriseIssuer2(scenarioID: String) async throws {
        let fixture = makeFixture()
        let scenario = try await enterpriseScenario(fixture: fixture, scenarioID: scenarioID)
        let offer = try await fixture.createOffer(scenario: scenario, platform: .ios)
        let walletId = "ios-enterprise-receive-\(scenario.id)-\(UUID().uuidString)"
        await clearTestData(walletId: walletId)

        let wallet = try await makeWallet(walletId: walletId, attestation: offer.attestation)
        _ = try await initializeSigningIdentity(wallet)

        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveCredential(wallet: wallet, offerURL: offerURL, transactionCode: offer.txCode)

        XCTAssertFalse(credentialIDs.isEmpty, "Should receive \(scenario.displayName) from Enterprise issuer2")
    }

    private func receiveAndPresentEnterpriseCredential(scenarioID: String) async throws {
        let fixture = makeFixture()
        let scenario = try await enterpriseScenario(fixture: fixture, scenarioID: scenarioID)
        XCTAssertTrue(scenario.supportsPresentation, "\(scenario.displayName) should support presentation")

        let offer = try await fixture.createOffer(scenario: scenario, platform: .ios)
        let walletId = "ios-enterprise-present-\(scenario.id)-\(UUID().uuidString)"
        await clearTestData(walletId: walletId)

        let wallet = try await makeWallet(walletId: walletId, attestation: offer.attestation)
        let bootstrapResult = try await initializeSigningIdentity(wallet)

        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveCredential(wallet: wallet, offerURL: offerURL, transactionCode: offer.txCode)
        XCTAssertFalse(credentialIDs.isEmpty, "Should receive \(scenario.displayName)")

        let credentials = try await wallet.credentials()
        XCTAssertFalse(credentials.isEmpty, "Should have stored \(scenario.displayName) credentials")

        let session = try await fixture.createVerifierSession(scenario: scenario, platform: .ios)
        let presentationURL = try XCTUnwrap(URL(string: session.authorizationRequestUri))
        guard case let .ready(preview) = try await wallet.previewPresentation(request: presentationURL) else {
            return XCTFail("Expected a presentation preview for the issued credential")
        }
        let selection = try XCTUnwrap(preview.credentialOptions.first { credentialIDs.contains($0.credential.id) }).selection
        let review = try await wallet.reviewPresentation(
            previewHandle: preview.previewHandle,
            selection: .init(credentials: [selection]),
            did: bootstrapResult.did
        )
        let presentResult = try await wallet.submitPresentation(review)
        assertTransmittedSuccess(
            presentResult,
            "Enterprise verifier2 presentation should succeed for \(scenario.displayName). Credentials: \(credentials), Result: \(presentResult)"
        )

        try await fixture.waitForVerifierSuccess(
            sessionID: session.sessionID,
            timeoutSeconds: verifierPollingTimeout
        )
    }

    private func enterpriseScenario(
        fixture: EnterpriseMobileFixture,
        scenarioID: String
    ) async throws -> EnterpriseMobileScenario {
        let scenarios = try await fixture.scenarios()
        return try XCTUnwrap(scenarios.first { $0.id == scenarioID })
    }
}

private enum EnterpriseIssuanceError: Error {
    case unexpectedOutcome
}

private func assertTransmittedSuccess(
    _ result: PresentationResult,
    _ message: @autoclosure () -> String,
    file: StaticString = #filePath,
    line: UInt = #line
) {
    guard case .acknowledged = result else {
        XCTFail(message(), file: file, line: line)
        return
    }
}

private func initializeSigningIdentity(_ wallet: Wallet) async throws -> SigningIdentity {
    guard case .active(let identity) = try await wallet.signingIdentity.initialize() else {
        throw WalletError.invalidInput("Expected an active test identity")
    }
    return identity
}

// Observe the issuer's callback instead of asking URLSession to load a custom URL scheme.
private final class ChallengeRedirectDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
