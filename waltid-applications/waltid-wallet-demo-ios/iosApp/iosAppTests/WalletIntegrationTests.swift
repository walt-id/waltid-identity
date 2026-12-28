import XCTest
import Security
@testable import iosApp
import TestHelpers
@testable import WalletSDK
import WalletDemoKeyAttestation
import WalletDemoSharingUI
import CryptoKit

/// iOS integration tests for the mobile wallet library.
///
/// Tests the Swift package facade that iOS apps consume directly.
/// Uses real iOS Keychain crypto, SQLDelight persistence, and OID4VCI/VP protocol
/// against public walt.id demo and EUDI test backends.
///
/// These are integration tests (not E2E UI tests) - they test the library directly
/// without UI automation.
final class WalletIntegrationTests: XCTestCase {
    /// Restores a Kotlin wallet export and authenticates the Swift re-export. Live runs also hand it back to Android.
    func testMigrationKotlinFileRoundTrip() async throws {
        let fixture = try await WalletMigrationFixture.load(for: Self.self)
        let profiles = try JSONDecoder().decode([MigrationCredentialProfile].self, from: fixture.profiles)
        let password = fixture.passphrase
        var phase = "open destination wallet"
        let wallet = try await Wallet(configuration: .init(walletID: "migration-" + UUID().uuidString,
            issuance: .init(migrationProfiles: profiles)))
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        do {
            phase = "read Kotlin document"
            try fixture.document.write(to: file, options: .atomic)
            phase = "authenticate Kotlin document"
            let review = try await wallet.previewMigrationImport(from: file, passphrase: password)
            XCTAssertEqual(review.items.filter { $0.action == .requestFromIssuer }.count, 2)
            if ProcessInfo.processInfo.environment["WALLET_MIGRATION_INTEROP"] == "1" {
                XCTAssertGreaterThan(review.historyCount, 1)
            } else {
                XCTAssertEqual(review.historyCount, 1) // The public reference file contains one deletion.
            }
            let transferable = try XCTUnwrap(review.items.first { $0.action == .restoreFromFile })
            XCTAssertEqual(transferable.credentialName, "Visitor pass")
            XCTAssertFalse(String(describing: review).contains(transferable.id))
            XCTAssertFalse(String(describing: transferable).contains(transferable.id))
            XCTAssertNotNil(transferable.validUntil)
            XCTAssertNil(transferable.reviewNumber)
            phase = "commit visitor pass"
            let receipt = try await review.restore(itemIDs: Set(review.items.map(\.id)), restoreHistory: true)
            XCTAssertEqual(receipt.items.filter { $0.disposition == .restored }.count, 1)
            XCTAssertEqual(receipt.history?.added, review.historyCount)
            XCTAssertEqual(receipt.history?.suppressed, 0)
            XCTAssertTrue(receipt.items.contains { $0.item.credentialType == transferable.credentialType && $0.disposition == .restored })
            guard case .visitIssuer(let visit) = try await receipt.nextReissuance() else {
                throw WalletError.internalFailure("Expected the selected PID issuer visit")
            }
            let issuer = try XCTUnwrap(profiles.first { $0.issuerType == .PIDProvider })
            XCTAssertEqual(visit.item.credentialType, issuer.credentialType)
            XCTAssertEqual(visit.item.credentialName, "Test PID")
            XCTAssertFalse(String(describing: receipt).contains(receipt.id))
            XCTAssertFalse(String(describing: visit).contains(receipt.id))
            let service = try await visit.begin()
            XCTAssertEqual(service, issuer.supplyPointURL)
            phase = "repeat with just the visitor pass selected"
            let repeated = try await wallet.previewMigrationImport(from: file, passphrase: password)
            let visitor = try XCTUnwrap(repeated.items.first { $0.action == .restoreFromFile })
            let skipped = try await repeated.restore(itemIDs: [visitor.id], restoreHistory: false)
            XCTAssertEqual(skipped.items.map(\.disposition), [.skipped, .skipped, .skipped])
            let pending = try await wallet.pendingMigrationRestores()
            XCTAssertEqual(pending.flatMap(\.items).map(\.disposition), [.pending, .pending])
            phase = "review Swift export"
            let export = try await wallet.reviewMigrationExport()
            XCTAssertEqual(export.items.count, 1)
            XCTAssertEqual(export.historyCount, review.historyCount)
            phase = "encrypt Swift document"
            try await export.export(includingValuesFor: Set(export.items.map(\.id)), passphrase: password, to: file)
            phase = "authenticate Swift export"
            let roundTrip = try await wallet.previewMigrationImport(from: file, passphrase: password)
            XCTAssertEqual(roundTrip.items.map(\.action), [.restoreFromFile])
            XCTAssertEqual(roundTrip.historyCount, review.historyCount)
            await roundTrip.discard()
            phase = "handoff Swift document"
            try await fixture.shareSwiftExport(at: file)
            phase = "leave history on the source"
            try await export.export(includingValuesFor: Set(export.items.map(\.id)), includeHistory: false, passphrase: password, to: file)
            let withoutHistory = try await wallet.previewMigrationImport(from: file, passphrase: password)
            XCTAssertEqual(withoutHistory.historyCount, 0)
            XCTAssertEqual(withoutHistory.items.map(\.action), [.restoreFromFile])
            await withoutHistory.discard()
        } catch {
            XCTFail("Migration failed during \(phase): \(error)")
            try? await wallet.deleteLocalData()
            return
        }
        try await wallet.deleteLocalData()
    }

    func testDemoItbAttestationSignatureKeyNonceAndUnassessedClaims() async throws {
        guard case .custom(let provider) = try await DemoKeyAttestationProviders.resolve(credentialIssuer: DemoKeyAttestationProviders.itbIssuer) else {
            return XCTFail("Expected the ITB test attester")
        }
        let proofKey = P256.Signing.PrivateKey().publicKey.x963Representation
        func base64URL(_ data: Data) -> String {
            data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
                .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        }
        func decode(_ text: String) throws -> Data {
            let base64 = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
            return try XCTUnwrap(Data(base64Encoded: base64 + String(repeating: "=", count: (4 - base64.count % 4) % 4)))
        }
        let proofJWK = ["kty": "EC", "crv": "P-256", "x": base64URL(Data(proofKey[1..<33])), "y": base64URL(Data(proofKey[33..<65]))]
        let proofJSON = try JSONSerialization.data(withJSONObject: proofJWK)
        let jwt = try await provider.attest(KeyAttestationRequest(
            credentialIssuer: DemoKeyAttestationProviders.itbIssuer,
            proofKeyJWK: String(decoding: proofJSON, as: UTF8.self), nonce: "fresh-nonce",
            requiredKeyStorage: nil, requiredUserAuthentication: nil
        ))
        let parts = jwt.split(separator: ".").map(String.init)
        guard parts.count == 3 else { XCTFail("Attestation is not a compact JWS"); return }
        let signer = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(provider.verificationPublicJWK.utf8)) as? [String: String])
        let x = try decode(try XCTUnwrap(signer["x"]))
        let y = try decode(try XCTUnwrap(signer["y"]))
        let publicKey = try P256.Signing.PublicKey(x963Representation: Data([4]) + x + y)
        let signature = try P256.Signing.ECDSASignature(rawRepresentation: decode(parts[2]))
        XCTAssertTrue(publicKey.isValidSignature(signature, for: Data((parts[0] + "." + parts[1]).utf8)))
        let header = try XCTUnwrap(JSONSerialization.jsonObject(with: decode(parts[0])) as? [String: Any])
        XCTAssertEqual(header["alg"] as? String, "ES256")
        XCTAssertEqual(header["typ"] as? String, "key-attestation+jwt")
        let payload = try XCTUnwrap(JSONSerialization.jsonObject(with: decode(parts[1])) as? [String: Any])
        XCTAssertEqual(payload["nonce"] as? String, "fresh-nonce")
        XCTAssertEqual((payload["attested_keys"] as? [[String: String]])?.first, proofJWK)
        let issuedAt = try XCTUnwrap(payload["iat"] as? Int64)
        let expiresAt = try XCTUnwrap(payload["exp"] as? Int64)
        XCTAssertEqual(expiresAt - issuedAt, 300)
        XCTAssertEqual(payload["key_storage"] as? [String], ["https://example.invalid/walt-id/itb/key-storage-unassessed"])
        XCTAssertEqual(payload["user_authentication"] as? [String], ["https://example.invalid/walt-id/itb/user-authentication-unassessed"])
        XCTAssertEqual(payload["certification"] as? String, "https://example.invalid/walt-id/itb/no-certification")
        let status = try XCTUnwrap(payload["key_storage_status"] as? [String: Any])
        XCTAssertEqual(try XCTUnwrap(status["exp"] as? Int64) - issuedAt, 3600)
        let statusBody = try XCTUnwrap(status["status"] as? [String: Any])
        let statusList = try XCTUnwrap(statusBody["status_list"] as? [String: Any])
        XCTAssertEqual(statusList["idx"] as? Int, 0)
        XCTAssertEqual(statusList["uri"] as? String, "https://example.invalid/walt-id/itb/no-status-list")
        guard case .walletProvider = try await DemoKeyAttestationProviders.resolve(credentialIssuer: DemoKeyAttestationProviders.itbIssuer + "/other") else {
            return XCTFail("Only the exact ITB issuer may use the ITB test attester")
        }
    }


    private let testWalletId = "ios-unit-test-wallet-\(UUID().uuidString)"
    private static let eudiPidSdJwtCredentialID = "eu.europa.ec.eudi.pid_vc_sd_jwt"
    private static let eudiEhicSdJwtCredentialID = "eu.europa.ec.eudi.ehic_sd_jwt_vc"
    private static func demoTransactionDataProfiles() throws -> [WalletTransactionDataProfile] {
        try demoTransactionProfiles(advertised: [
            "org.waltid.transaction-data.payment-authorization", "org.waltid.transaction-data.account-access",
        ])
    }

    // Timeouts (aligned with Android for cross-platform consistency)
    private let verifierPollingTimeout: TimeInterval = 30  // 30 sec - backend verification

    // MARK: - Wallet Fixtures

    private func makeWallet(walletId: String? = nil) async throws -> Wallet {
        try await Wallet(
            configuration: WalletConfiguration(
                walletID: walletId ?? testWalletId,
                keyAuthorization: .init(policy: .none),
                presentation: .init(
                    transactionDataProfiles: try Self.demoTransactionDataProfiles()
                )
            )
        )
    }

    private func makeEudiWallet(walletId: String? = nil) async throws -> Wallet {
        try await Wallet(
            configuration: WalletConfiguration(
                walletID: walletId ?? testWalletId,
                keyAuthorization: .init(policy: .none),
                issuance: .init(keyAttestation: { try await DemoKeyAttestationProviders.resolve(credentialIssuer: $0) }),
                presentation: .init(
                    verifierTrust: WalletClientIDTrustConfiguration(
                        x509TrustAnchorsPEM: [EudiTestBackend.verifierTrustAnchorPEM],
                        registrationTrustAnchorsPEM: [EudiTestBackend.registrationTrustAnchorPEM],
                        registrationStatusSignerCertificates: [EudiTestBackend.registrationStatusListURI: EudiTestBackend.registrationStatusSignerPEM]
                    ),
                    transactionDataProfiles: try Self.demoTransactionDataProfiles()
                )
            )
        )
    }

    private func makeSignedMetadataWallet(walletId: String) async throws -> Wallet {
        try await Wallet(
            configuration: WalletConfiguration(
                walletID: walletId,
                keyAuthorization: .init(policy: .none),
                issuance: .init(metadataTrustResolver: PublicDemoIssuerMetadataTrustResolver()),
                presentation: .init(
                    verifierTrust: WalletClientIDTrustConfiguration(
                        preRegisteredClientMetadataJSON: [
                            DemoBackend.verifierClientID: DemoBackend.verifierRequestObjectClientMetadataJSON,
                        ]
                    ),
                    transactionDataProfiles: try Self.demoTransactionDataProfiles()
                )
            )
        )
    }

    private func makeWallet(persistence: WalletPersistence) async throws -> Wallet {
        try await Wallet(
            configuration: WalletConfiguration(
                walletID: testWalletId,
                persistence: persistence,
                keyAuthorization: .init(policy: .none),
                presentation: .init(transactionDataProfiles: try Self.demoTransactionDataProfiles())
            )
        )
    }

    private func startIssuance(
        wallet: Wallet,
        offerURL: URL
    ) async throws -> IssuanceSession {
        try await wallet.startIssuance(
            IssuanceRequest(
                offer: offerURL
            )
        )
    }

    private func receiveIssuedCredentials(
        wallet: Wallet,
        offerURL: URL,
        transactionCode: String? = nil
    ) async throws -> [String] {
        let session = try await startIssuance(wallet: wallet, offerURL: offerURL)
        guard case .preAuthorized(let grant) = session.grant else {
            throw WalletError.invalidInput("Unexpected grant for this test offer")
        }
        let outcome = try await grant.accept(transactionCode: transactionCode, clientID: "eudiw-abca")
        guard case let .stored(_, issued) = outcome else {
            if case let .failed(_, failure, _, _) = outcome {
                XCTFail("Issuance failed [\(failure.code)]: \(failure.message)")
            }
            throw WalletIntegrationError.unexpectedIssuanceOutcome
        }
        return issued.map(\.id)
    }

    // MARK: - Tests (mirror Android WalletCore.WalletIntegrationTest.kt)

    func testAppHostedWalletValidatesSignedRequestObjectCertificateChain() async throws {
        let wallet = try await Wallet(
            configuration: WalletConfiguration(
                walletID: testWalletId,
                keyAuthorization: .init(policy: .none),
                presentation: .init(
                    verifierTrust: WalletClientIDTrustConfiguration(
                        x509TrustAnchorsPEM: [X509RequestObjectFixture.trustAnchorPEM]
                    )
                )
            )
        )
        _ = try await initializeSigningIdentity(wallet)

        let result = try await wallet.previewPresentation(request: X509RequestObjectFixture.authorizationRequestURL)
        guard case let .ready(preview) = result else {
            XCTFail("The pinned X.509 Request Object should authenticate and produce a preview: \(result)")
            return
        }
        let request = preview.sharingReview().request
        XCTAssertNil(request.requester)
        XCTAssertEqual(request.requestEvidence, .init(authentication: .signatureVerified))
        XCTAssertTrue(preview.credentialOptions.isEmpty)
        XCTAssertEqual(preview.credentialRequirements, [
            try PresentationCredentialRequirement(options: [["test_credential"]], required: false)
        ])
    }

    func testAppHostedWalletRejectsUntrustedSignedRequestObjectCertificateChain() async throws {
        let wallet = try await Wallet(
            configuration: WalletConfiguration(
                walletID: testWalletId,
                keyAuthorization: .init(policy: .none),
                presentation: .init(
                    verifierTrust: WalletClientIDTrustConfiguration(
                        x509TrustAnchorsPEM: [EudiTestBackend.verifierTrustAnchorPEM],
                        registrationTrustAnchorsPEM: [EudiTestBackend.registrationTrustAnchorPEM],
                        registrationStatusSignerCertificates: [EudiTestBackend.registrationStatusListURI: EudiTestBackend.registrationStatusSignerPEM]
                    )
                )
            )
        )

        do {
            _ = try await wallet.previewPresentation(request: X509RequestObjectFixture.authorizationRequestURL)
            XCTFail("Expected the signed Request Object to be rejected without the pinned trust anchor")
        } catch {
            let description = String(describing: error)
            XCTAssertFalse(description.contains("No matches found for required credential queries"), description)
            XCTAssertTrue(
                description.contains("X509TrustAnchorMismatch") ||
                    description.contains("InvalidSignature") ||
                    description.contains("MissingX509TrustAnchors"),
                description
            )
        }
    }

    func testBootstrapAndAdditionalKeysDefaultToNoDid() async throws {
        let wallet = try await makeWallet()

        let result = try await initializeSigningIdentity(wallet)

        XCTAssertNil(result.did)
        let direct = try await wallet.createIssuanceHolderKeys(count: 1)
        XCTAssertNil(try XCTUnwrap(direct.first).did)
        let associated = try await wallet.createIssuanceHolderKeys(count: 1, didMethod: "key")
        XCTAssertTrue(try XCTUnwrap(associated.first?.did).hasPrefix("did:key:"))
    }

    func testManagedEncryptedWalletBootstrapsAcrossRecreation() async throws {
        let wallet1 = try await makeWallet()

        let first = try await initializeSigningIdentity(wallet1)
        XCTAssertNil(first.did)
        try await wallet1.close()

        let wallet2 = try await makeWallet()
        addTeardownBlock { try await wallet2.close() }
        let second = try await initializeSigningIdentity(wallet2)

        XCTAssertEqual(second.did, first.did, "Encrypted wallet state should survive wallet facade recreation")
        XCTAssertEqual(second.keyID, first.keyID, "Encrypted wallet key reference should survive wallet facade recreation")
    }

    // Reopening a wallet from the shared App Group and Keychain group is covered by
    // SharedWalletConfigurationTests, which asserts the same reopen plus the access-group placement
    // and the provider extension's own entry point.

    func testDeleteLocalDataRemovesManagedEncryptedWalletState() async throws {
        let wallet1 = try await makeWallet()
        let first = try await initializeSigningIdentity(wallet1)

        try await wallet1.deleteLocalData()

        let wallet2 = try await makeWallet()
        addTeardownBlock { try await wallet2.close() }
        let second = try await initializeSigningIdentity(wallet2)

        XCTAssertNotEqual(second.keyID, first.keyID, "Deleting local data should remove the persisted platform key reference")
    }

    func testAppHostedKeychainKeySurvivesLookupAndDeletion() throws {
        let tag = Data("id.walt.wallet.tests.keychain.\(UUID().uuidString)".utf8)
        let query: [CFString: Any] = [
            kSecClass: kSecClassKey,
            kSecAttrApplicationTag: tag,
            kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom,
        ]
        defer {
            SecItemDelete(query as CFDictionary)
        }

        var createError: Unmanaged<CFError>?
        let attributes: [CFString: Any] = [
            kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeySizeInBits: 256,
            kSecPrivateKeyAttrs: [
                kSecAttrIsPermanent: true,
                kSecAttrApplicationTag: tag,
            ],
        ]
        let createdKey = try XCTUnwrap(
            SecKeyCreateRandomKey(attributes as CFDictionary, &createError),
            "Could not create a permanent app-hosted Keychain key: \(String(describing: createError?.takeRetainedValue()))"
        )

        var lookupResult: CFTypeRef?
        var lookupQuery = query
        lookupQuery[kSecReturnRef] = true
        XCTAssertEqual(SecItemCopyMatching(lookupQuery as CFDictionary, &lookupResult), errSecSuccess)
        let restoredKey = try XCTUnwrap(lookupResult, "Keychain lookup should return the persisted key") as! SecKey

        let algorithm = SecKeyAlgorithm.ecdsaSignatureMessageX962SHA256
        XCTAssertTrue(SecKeyIsAlgorithmSupported(restoredKey, .sign, algorithm))
        let message = Data("app-hosted keychain lifecycle".utf8)
        var signingError: Unmanaged<CFError>?
        let signature = try XCTUnwrap(
            SecKeyCreateSignature(restoredKey, algorithm, message as CFData, &signingError) as Data?,
            "Could not sign with the restored Keychain key: \(String(describing: signingError?.takeRetainedValue()))"
        )
        let publicKey = try XCTUnwrap(SecKeyCopyPublicKey(createdKey), "Keychain key should have a public key")
        XCTAssertTrue(
            SecKeyVerifySignature(publicKey, algorithm, message as CFData, signature as CFData, nil),
            "A signature from the restored Keychain key should verify"
        )

        XCTAssertEqual(SecItemDelete(query as CFDictionary), errSecSuccess)
        var deletedLookupResult: CFTypeRef?
        XCTAssertEqual(
            SecItemCopyMatching(lookupQuery as CFDictionary, &deletedLookupResult),
            errSecItemNotFound,
            "Deleted Keychain keys must not be restorable"
        )
    }

    func testCustomCredentialStoreRetainsPlatformSigningKeys() async throws {
        let store = RecordingWalletCredentialStore()
        let persistence = WalletPersistence(
            credentialStore: { _ in store }
        )
        let wallet = try await makeWallet(persistence: persistence)

        let bootstrap = try await initializeSigningIdentity(wallet)
        let credentials = try await wallet.credentials()
        let initialReads = await store.listCredentialsCalls
        try await wallet.close()
        let reopenedWallet = try await makeWallet(persistence: persistence)
        let reopenedBootstrap = try await initializeSigningIdentity(reopenedWallet)
        let reopenedCredentials = try await reopenedWallet.credentials()
        let listCredentialsCalls = await store.listCredentialsCalls

        XCTAssertNil(bootstrap.did)
        XCTAssertTrue(credentials.isEmpty)
        XCTAssertNil(reopenedBootstrap.did)
        XCTAssertEqual(reopenedBootstrap.keyID, bootstrap.keyID, "Platform signing-key reference should survive wallet facade recreation")
        XCTAssertTrue(reopenedCredentials.isEmpty)
        // With registration disabled, only the explicit reads should reach the custom store.
        XCTAssertEqual(initialReads, 1)
        XCTAssertEqual(listCredentialsCalls, 2)

        try await reopenedWallet.deleteLocalData()
    }

    func testTwoWalletIDsCannotOpenTheSameLiveSwiftStore() async throws {
        let sharedActor = RecordingWalletCredentialStore()
        let persistence = WalletPersistence(credentialStore: { _ in sharedActor })
        let first = try await makeWallet(persistence: persistence)
        addTeardownBlock { try await first.deleteLocalData() }
        do {
            let other = try await Wallet(configuration: .init(walletID: testWalletId + "-other", persistence: persistence))
            try await other.close()
            XCTFail("The same Swift store was accepted for two wallet IDs")
        } catch WalletError.storageInUse {
            // Both Swift adapters identify the same actor.
        }
    }

    func testErasingSwiftValueStoresRequiresClosingTheirPeers() async throws {
        let backing = RecordingWalletCredentialStore()
        let base = testWalletId + "-value"
        let first = try await Wallet(configuration: .init(
            walletID: base, persistence: WalletPersistence(credentialStore: { _ in ValueCredentialStore(backing: backing) })
        ))
        addTeardownBlock { try await first.close() }
        let other = try await Wallet(configuration: .init(
            walletID: base + "-other", persistence: WalletPersistence(credentialStore: { _ in ValueCredentialStore(backing: backing) })
        ))
        addTeardownBlock { try await other.close() }
        let independent = try await Wallet(configuration: .init(
            walletID: base + "-independent",
            persistence: WalletPersistence(credentialStore: { _ in RecordingWalletCredentialStore() })
        ))
        addTeardownBlock { try await independent.close() }
        try await independent.deleteLocalData()

        do {
            try await first.deleteLocalData()
            XCTFail("A second wallet still owns the shared credential store")
        } catch {
            guard case WalletError.storageInUse = error else { throw error }
        }
        try await other.close()
        try await first.deleteLocalData()
        try await other.deleteLocalData()
    }

    func testProvidedDatabaseKeyProviderBootstrapsAcrossRecreationAndDeletesProviderKey() async throws {
        let provider = RecordingDatabaseEncryptionKeyProvider()
        let persistence = WalletPersistence(databaseKeySource: .provided(provider))
        let wallet1 = try await makeWallet(persistence: persistence)

        let first = try await initializeSigningIdentity(wallet1)

        try await wallet1.close()
        let wallet2 = try await makeWallet(persistence: persistence)
        let second = try await initializeSigningIdentity(wallet2)
        let requestedKeys = await provider.requestedKeys

        XCTAssertEqual(second.did, first.did, "Provided database key should reopen encrypted wallet state")
        XCTAssertEqual(second.keyID, first.keyID, "Provided database key should preserve platform key references")
        XCTAssertEqual(
            requestedKeys,
            [
                "\(testWalletId):wallet-\(testWalletId)",
                "\(testWalletId):wallet-\(testWalletId)"
            ]
        )

        try await wallet2.deleteLocalData()
        let deletedKeys = await provider.deletedKeys

        XCTAssertEqual(deletedKeys, ["\(testWalletId):wallet-\(testWalletId)"])
    }

    func testReceiveEudiPidSdJwtFromEudi() async throws {
        let wallet = try await makeEudiWallet()
        addTeardownBlock { try await wallet.close() }
        _ = try await initializeSigningIdentity(wallet)

        let offer = try await EudiTestBackend.shared.generateOffer(credentialId: Self.eudiPidSdJwtCredentialID)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let session = try await startIssuance(wallet: wallet, offerURL: offerURL)
        XCTAssertFalse(session.offer.issuer.identifier.isEmpty)
        XCTAssertFalse(session.offer.credentials.isEmpty)
        XCTAssertTrue(session.offer.credentials.allSatisfy {
            !$0.configurationID.isEmpty && !$0.format.isEmpty
        })
        XCTAssertNotNil(session.offer.transactionCode, "EUDI offer should require a transaction code")
        guard case .preAuthorized(let grant) = session.grant else {
            throw WalletError.invalidInput("Unexpected grant for this test offer")
        }
        let outcome = try await grant.accept(transactionCode: offer.txCode, clientID: "eudiw-abca")
        guard case let .stored(_, issued) = outcome else {
            if case let .failed(_, failure, _, _) = outcome {
                XCTFail("Issuance failed [\(failure.code)]: \(failure.message)")
            }
            throw WalletIntegrationError.unexpectedIssuanceOutcome
        }
        let credentialIDs = issued.map(\.id)

        XCTAssertFalse(credentialIDs.isEmpty, "Should receive at least one credential")
        _ = try await checkEudiPidStatus(wallet, ids: credentialIDs)
    }

    private func checkEudiPidStatus(_ wallet: Wallet, ids: [String]) async throws -> [CredentialStatusRecord] {
        let results = try await wallet.refreshCredentialStatuses(ids: ids, force: true)
        XCTAssertEqual(Set(results.map { $0.reference.credentialID }), Set(ids))
        for result in results { XCTAssertEqual(result.outcome, .completed) }
        let snapshot = try await wallet.credentialStatusSnapshot()
        let records = snapshot.credentials.filter { ids.contains($0.credentialID) }
        XCTAssertEqual(records.count, ids.count)
        for record in records {
            let status = record.value.presentation
            XCTAssertEqual(status.kind, .checked, "EUDI PID must have authenticated status, not merely a completed attempt")
            XCTAssertEqual(status.freshness, .fresh)
            XCTAssertEqual(status.coverage, .complete)
            XCTAssertEqual(status.issue, .none)
            XCTAssertNil(status.failure)
            XCTAssertNotNil(status.lastCheckedAt)
            XCTAssertEqual(status.references.count, 1)
            XCTAssertEqual(status.references.first?.protocolName, "TOKEN_STATUS_LIST")
            XCTAssertEqual(status.references.first?.result, .clear)
        }
        return records
    }

    func testReceiveEudiPidSdJwtCredentialFromDemoIssuer2() async throws {
        try await receiveCredentialFromDemoIssuer2(scenarioID: "eudi-pid-sdjwt")
    }

    func testReceiveEudiPidMdocCredentialFromDemoIssuer2() async throws {
        try await receiveCredentialFromDemoIssuer2(scenarioID: "eudi-pid-mdoc")
    }

    func testReceiveIsoMdlCredentialFromDemoIssuer2() async throws {
        try await receiveCredentialFromDemoIssuer2(scenarioID: "iso-mdl")
    }

    func testReceiveAndPresentUsingSignedMetadataAgainstDemoIssuer2AndVerifier2() async throws {
        let scenario = try demoPresentationScenario("eudi-pid-mdoc")
        let walletID = "ios-demo-signed-\(UUID().uuidString)"
        let wallet = try await makeSignedMetadataWallet(walletId: walletID)
        let bootstrap = try await initializeSigningIdentity(wallet)
        let offer = try await DemoBackend.shared.createOffer(scenario: scenario)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))

        let issuanceSession = try await startIssuance(wallet: wallet, offerURL: offerURL)
        guard case let .signed(issuerProvenance) = issuanceSession.offer.issuer.metadataProvenance else {
            return XCTFail("Expected signed issuer metadata provenance")
        }
        XCTAssertFalse(issuerProvenance.compactJWT.isEmpty)
        XCTAssertEqual("ES256", issuerProvenance.algorithm)
        XCTAssertNotNil(issuerProvenance.keyID)
        XCTAssertEqual(.trustedIssuer, issuerProvenance.trustType)

        guard case .preAuthorized(let grant) = issuanceSession.grant else {
            throw WalletError.invalidInput("Unexpected grant for this test offer")
        }
        let outcome = try await grant.accept(transactionCode: offer.txCode, clientID: "eudiw-abca")
        guard case let .stored(_, issued) = outcome else {
            if case let .failed(_, failure, _, _) = outcome {
                XCTFail("Issuance failed [\(failure.code)]: \(failure.message)")
            }
            throw WalletIntegrationError.unexpectedIssuanceOutcome
        }
        let credentialIDs = issued.map(\.id)
        XCTAssertFalse(credentialIDs.isEmpty, "Should receive a credential from reviewed signed metadata")

        let signedSession: DemoVerifierSession
        do {
            signedSession = try await DemoBackend.shared.createVerifierSession(scenario: scenario, signedRequest: true)
        } catch is PublicDemoSignedRequestContractUnavailable {
            throw XCTSkip("Public demo verifier2 has not deployed the signed inline Request Object contract")
        }
        let presentationURL = try XCTUnwrap(URL(string: signedSession.authorizationRequestUri))
        let preview = try requireReadyPreview(try await wallet.previewPresentation(request: presentationURL))
        guard case let .authenticated(compactRequestObject, algorithm, keyID, clientIdentificationMethod) = preview.request.requestAuthentication else {
            return XCTFail("Expected authenticated signed verifier request")
        }
        XCTAssertFalse(compactRequestObject.isEmpty)
        XCTAssertEqual("ES256", algorithm)
        XCTAssertNotNil(keyID)
        XCTAssertEqual(.preRegistered, clientIdentificationMethod)

        let review = try await wallet.reviewPresentation(
            previewHandle: preview.previewHandle,
            selection: .init(credentials: preview.credentialOptions.map(\.selection)),
            did: bootstrap.did
        )
        let result = try await wallet.submitPresentation(review)
        assertTransmittedSuccess(result, "Signed public demo presentation should succeed")
        try await DemoBackend.shared.waitForVerifierSuccess(
            sessionID: signedSession.sessionID,
            timeoutSeconds: verifierPollingTimeout
        )
    }

    func testReceiveAndPresentEudiEhicSdJwtAgainstEudi() async throws {
        throw XCTSkip("EUDI issuer uses urn:eudi:ehic:1 but verifier registration permits urn:eu.europa.ec.eudi:ehic:1 - PR2651 discussion_r4963018161")
    }

    func testPreviewAndSubmitEudiEhicSdJwtAgainstEudi() async throws {
        throw XCTSkip("EUDI issuer uses urn:eudi:ehic:1 but verifier registration permits urn:eu.europa.ec.eudi:ehic:1 - PR2651 discussion_r4963018161")
    }

    func testReceiveAndPresentEudiPidSdJwtAgainstEudi() async throws {
        try await receiveAndPresentEudiCredential(credentialID: Self.eudiPidSdJwtCredentialID)
    }

    func testPreviewAndSubmitEudiPidSdJwtAgainstEudi() async throws {
        try await previewAndSubmitEudiCredential(credentialID: Self.eudiPidSdJwtCredentialID)
    }

    func testReceiveAndPresentEudiPidSdJwtAgainstDemoIssuer2AndVerifier2() async throws {
        try await receiveAndPresentDemoCredential(scenarioID: "eudi-pid-sdjwt")
    }

    func testReceiveAndPresentEudiPidMdocAgainstDemoIssuer2AndVerifier2() async throws {
        try await receiveAndPresentDemoCredential(scenarioID: "eudi-pid-mdoc")
    }

    func testPreviewAndSubmitEudiPidSdJwtAgainstDemoIssuer2AndVerifier2() async throws {
        try await previewAndSubmitDemoCredential(scenarioID: "eudi-pid-sdjwt")
    }

    func testPreviewAndSubmitEudiPidMdocAgainstDemoIssuer2AndVerifier2() async throws {
        try await previewAndSubmitDemoCredential(scenarioID: "eudi-pid-mdoc")
    }

    func testRejectPresentationAgainstDemoVerifier2() async throws {
        let scenario = try demoPresentationScenario("eudi-pid-sdjwt")
        let walletId = "ios-demo-reject-\(scenario.id)-\(UUID().uuidString)"

        let wallet = try await makeWallet(walletId: walletId)
        _ = try await initializeSigningIdentity(wallet)
        let session = try await DemoBackend.shared.createResponseBoundVerifierSession(scenario: scenario)
        let presentationURL = try XCTUnwrap(URL(string: session.authorizationRequestUri))
        let previewResult = try await wallet.previewPresentation(request: presentationURL)
        let previewHandle: PresentationPreviewHandle
        switch previewResult {
        case .ready(let preview):
            previewHandle = preview.previewHandle
        case .invalid(let error):
            previewHandle = error.previewHandle
        }
        let result = try await wallet.rejectPresentation(previewHandle: previewHandle)

        assertTransmittedSuccess(result, "Wallet should deliver access_denied to public demo verifier2: \(result)")
        let info = try await DemoBackend.shared.waitForVerifierFailure(
            sessionID: session.sessionID,
            expectedError: "access_denied",
            timeoutSeconds: verifierPollingTimeout
        )
        let failure = try XCTUnwrap(info["failure"] as? [String: Any])
        XCTAssertEqual(failure["type"] as? String, "wallet_error_response")
    }

    func testInvalidTransactionDataCanBeReviewedAndReportedWithoutBackendSupport() async throws {
        let walletId = "ios-invalid-transaction-data-\(UUID().uuidString)"
        let wallet = try await makeWallet(walletId: walletId)
        _ = try await initializeSigningIdentity(wallet)
        let presentationURL = try invalidTransactionDataPresentationURL()

        let previewResult = try await wallet.previewPresentation(request: presentationURL)
        guard case .invalid(let error) = previewResult else {
            return XCTFail("Expected invalid_transaction_data, got \(previewResult)")
        }

        XCTAssertEqual(error.code, .invalidTransactionData)
        XCTAssertEqual(error.request.clientID, "redirect_uri:https://verifier.example/callback")

        let result = try await wallet.rejectPresentation(previewHandle: error.previewHandle)
        XCTAssertEqual(
            result,
            .openURL(URL(string: "https://verifier.example/callback#error=invalid_transaction_data&state=state-123")!)
        )
    }

    func testReceiveAndPresentIsoMdlAgainstDemoIssuer2AndVerifier2() async throws {
        try await receiveAndPresentDemoCredential(scenarioID: "iso-mdl")
    }

    func testEudiPidSdJwtPersistsAcrossControllerRecreation() async throws {
        let walletId = "ios-eudi-pid-sd-jwt-persistence-\(UUID().uuidString)"
        let wallet1 = try await makeEudiWallet(walletId: walletId)
        addTeardownBlock { try await wallet1.close() }
        _ = try await initializeSigningIdentity(wallet1)

        let offer = try await EudiTestBackend.shared.generateOffer(credentialId: Self.eudiPidSdJwtCredentialID)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveIssuedCredentials(
            wallet: wallet1,
            offerURL: offerURL,
            transactionCode: offer.txCode
        )
        XCTAssertFalse(credentialIDs.isEmpty, "Should receive at least one credential")

        let checked = try await checkEudiPidStatus(wallet1, ids: credentialIDs)
        let checkedByID = Dictionary(uniqueKeysWithValues: checked.map { ($0.credentialID, $0.value.presentation) })
        try await wallet1.close()
        let wallet2 = try await makeEudiWallet(walletId: walletId)
        addTeardownBlock { try await wallet2.close() }

        _ = try await initializeSigningIdentity(wallet2)
        let credentials = try await wallet2.credentials()
        XCTAssertEqual(Set(credentials.map(\.id)), Set(credentialIDs))
        let restored = try await wallet2.credentialStatusSnapshot()
        XCTAssertEqual(Set(restored.credentials.map(\.credentialID)), Set(credentialIDs))
        for record in restored.credentials {
            let previous = try XCTUnwrap(checkedByID[record.credentialID])
            let freshUntil = try XCTUnwrap(previous.references.first?.freshUntil)
            XCTAssertEqual(record.value.presentation.lastCheckedAt, previous.lastCheckedAt)
            XCTAssertEqual(record.value.presentation.references.first?.freshUntil, freshUntil)
            XCTAssertEqual(record.value.presentation.freshness, restored.evaluatedAt < freshUntil ? .fresh : .stale,
                           "Restored evidence must honor its original freshness deadline")
        }
        let refreshed = try await checkEudiPidStatus(wallet2, ids: credentialIDs)
        for record in refreshed {
            let previousCheck = try XCTUnwrap(checkedByID[record.credentialID]?.lastCheckedAt)
            XCTAssertGreaterThan(try XCTUnwrap(record.value.presentation.lastCheckedAt),
                                 previousCheck)
        }
    }

    func testDemoCredentialPersistsAcrossControllerRecreation() async throws {
        let scenario = DemoBackend.persistenceScenario
        let walletId = "ios-demo-persist-\(scenario.id)-\(UUID().uuidString)"

        let wallet1 = try await makeWallet(walletId: walletId)
        let bootstrapResult = try await initializeSigningIdentity(wallet1)
        let did = bootstrapResult.did

        let offer = try await DemoBackend.shared.createOffer(scenario: scenario)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveIssuedCredentials(wallet: wallet1, offerURL: offerURL)
        XCTAssertFalse(
            credentialIDs.isEmpty,
            "Should receive \(scenario.displayName) from public demo issuer2"
        )

        let wallet2 = try await makeWallet(walletId: walletId)
        _ = try await initializeSigningIdentity(wallet2)
        let credentials = try await wallet2.credentials()
        XCTAssertFalse(credentials.isEmpty, "public demo credential should persist across controller recreation")
        try assertStoredCredentialDisplayData(scenario: scenario, credentials: credentials)

        let session = try await DemoBackend.shared.createVerifierSession(scenario: scenario)
        let presentationURL = try XCTUnwrap(URL(string: session.authorizationRequestUri))
        guard case let .ready(preview) = try await wallet2.previewPresentation(request: presentationURL) else {
            return XCTFail("Expected a presentation preview for the issued credential")
        }
        let selection = try XCTUnwrap(preview.credentialOptions.first { credentialIDs.contains($0.credential.id) }).selection
        let review = try await wallet2.reviewPresentation(
            previewHandle: preview.previewHandle,
            selection: .init(credentials: [selection]),
            did: did
        )
        let presentResult = try await wallet2.submitPresentation(review)

        assertTransmittedSuccess(
            presentResult,
            "Should present persisted public demo credential for \(scenario.displayName). Credentials: \(credentials), Result: \(presentResult)"
        )

        try await DemoBackend.shared.waitForVerifierSuccess(
            sessionID: session.sessionID,
            timeoutSeconds: verifierPollingTimeout
        )

        // Exercise the app-hosted worker with real persisted rows and the original Keychain namespace.
        let enrollment = try await wallet2.setCredentialStatusMaintenance(.enabled)
        let binding = try XCTUnwrap(enrollment?.binding)
        do {
            let progress = try await Wallet.refreshDueStatusesForExistingWallet(binding: binding)
            guard case let .finished(checked, unchanged, remaining, _) = progress else {
                throw WalletError.invalidInput("Expected the worker to reopen the managed wallet")
            }
            XCTAssertEqual(checked + unchanged, credentials.count)
            XCTAssertEqual(remaining, 0)
            _ = try await wallet2.setCredentialStatusMaintenance(.off)
        } catch {
            _ = try? await wallet2.setCredentialStatusMaintenance(.off)
            throw error
        }
    }

    private func receiveAndPresentEudiCredential(credentialID: String) async throws {
        let walletId = "ios-eudi-present-\(UUID().uuidString)"
        let wallet = try await makeEudiWallet(walletId: walletId)
        let bootstrapResult = try await initializeSigningIdentity(wallet)

        let offer = try await EudiTestBackend.shared.generateOffer(credentialId: credentialID)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveIssuedCredentials(
            wallet: wallet,
            offerURL: offerURL,
            transactionCode: offer.txCode
        )
        XCTAssertFalse(credentialIDs.isEmpty, "Should receive EUDI credential \(credentialID)")

        let credentials = try await wallet.credentials()
        XCTAssertFalse(credentials.isEmpty, "Should store EUDI credential \(credentialID)")

        let offeredCredentialID = await EudiTestBackend.shared.extractCredentialIdFromOfferUrl(offerUrl: offer.offerUrl)
        let transaction = try await EudiTestBackend.shared.createVerifierTransaction(credentialId: offeredCredentialID)
        let presentationURL = try XCTUnwrap(URL(string: transaction.authorizationRequestUri))
        guard case let .ready(preview) = try await wallet.previewPresentation(request: presentationURL) else {
            return XCTFail("Expected a presentation preview for the issued credential")
        }
        let selection = try XCTUnwrap(preview.credentialOptions.first { credentialIDs.contains($0.credential.id) }).selection
        let review = try await wallet.reviewPresentation(
            previewHandle: preview.previewHandle,
            selection: .init(credentials: [selection]),
            did: bootstrapResult.did
        )
        let result = try await wallet.submitPresentation(review)
        assertTransmittedSuccess(
            result,
            "EUDI presentation should succeed for \(credentialID). Credentials: \(credentials), Result: \(result)"
        )

        try await TestHelpers.waitForVerifierSuccess(
            transactionID: transaction.transactionId,
            timeoutSeconds: verifierPollingTimeout
        )
    }

    private func previewAndSubmitEudiCredential(credentialID: String) async throws {
        let walletId = "ios-eudi-preview-submit-\(UUID().uuidString)"
        let wallet = try await makeEudiWallet(walletId: walletId)
        let bootstrapResult = try await initializeSigningIdentity(wallet)

        let offer = try await EudiTestBackend.shared.generateOffer(credentialId: credentialID)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveIssuedCredentials(
            wallet: wallet,
            offerURL: offerURL,
            transactionCode: offer.txCode
        )
        XCTAssertFalse(credentialIDs.isEmpty, "Should receive EUDI credential \(credentialID)")

        let offeredCredentialID = await EudiTestBackend.shared.extractCredentialIdFromOfferUrl(offerUrl: offer.offerUrl)
        let transaction = try await EudiTestBackend.shared.createVerifierTransaction(credentialId: offeredCredentialID)
        let presentationURL = try XCTUnwrap(URL(string: transaction.authorizationRequestUri))
        let previewResult = try await wallet.previewPresentation(request: presentationURL)
        let preview = try requireReadyPreview(previewResult)
        XCTAssertFalse(
            preview.credentialOptions.isEmpty,
            "Should preview a matching EUDI credential for \(credentialID): \(preview)"
        )
        XCTAssertTrue(
            preview.credentialOptions.allSatisfy { credentialIDs.contains($0.credential.id) },
            "Preview should only offer credentials received in this test. Received: \(credentialIDs), Preview: \(preview)"
        )
        guard case .required = preview.request.responseEncryption else {
            return XCTFail("EUDI verifier should request an encrypted response: \(preview)")
        }

        let review = try await wallet.reviewPresentation(
            previewHandle: preview.previewHandle,
            selection: .init(credentials: preview.credentialOptions.map(\.selection)),
            did: bootstrapResult.did
        )
        let result = try await wallet.submitPresentation(review)
        assertTransmittedSuccess(
            result,
            "EUDI stepwise presentation should succeed for \(credentialID). Preview: \(preview), Result: \(result)"
        )

        try await TestHelpers.waitForVerifierSuccess(
            transactionID: transaction.transactionId,
            timeoutSeconds: verifierPollingTimeout
        )
    }

    private func previewAndSubmitDemoCredential(scenarioID: String) async throws {
        let scenario = try demoPresentationScenario(scenarioID)
        let walletId = "ios-demo-preview-submit-\(scenario.id)-\(UUID().uuidString)"

        let wallet = try await makeWallet(walletId: walletId)
        let bootstrapResult = try await initializeSigningIdentity(wallet)
        let did = bootstrapResult.did

        let offer = try await DemoBackend.shared.createOffer(scenario: scenario)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveIssuedCredentials(wallet: wallet, offerURL: offerURL)
        XCTAssertFalse(
            credentialIDs.isEmpty,
            "Should receive \(scenario.displayName) from public demo issuer2"
        )

        let session = try await DemoBackend.shared.createVerifierSession(scenario: scenario)
        let presentationURL = try XCTUnwrap(URL(string: session.authorizationRequestUri))
        let previewResult = try await wallet.previewPresentation(request: presentationURL)
        let preview = try requireReadyPreview(previewResult)
        XCTAssertFalse(
            preview.credentialOptions.isEmpty,
            "Should preview at least one matching credential for \(scenario.displayName): \(preview)"
        )
        XCTAssertTrue(
            preview.credentialOptions.allSatisfy { credentialIDs.contains($0.credential.id) },
            "Preview should only offer credentials received in this test. Received: \(credentialIDs), Preview: \(preview)"
        )

        let review = try await wallet.reviewPresentation(
            previewHandle: preview.previewHandle,
            selection: .init(credentials: preview.credentialOptions.map(\.selection)),
            did: did
        )
        let result = try await wallet.submitPresentation(review)

        assertTransmittedSuccess(
            result,
            "public demo verifier2 stepwise presentation should succeed for \(scenario.displayName). Preview: \(preview), Result: \(result)"
        )

        try await DemoBackend.shared.waitForVerifierSuccess(
            sessionID: session.sessionID,
            timeoutSeconds: verifierPollingTimeout
        )
    }

    private func requireReadyPreview(_ result: PresentationPreviewResult) throws -> PresentationPreview {
        switch result {
        case .ready(let preview):
            return preview
        case .invalid(let error):
            XCTFail("Expected a valid presentation preview, got \(error.code.rawValue): \(error.message)")
            throw NSError(
                domain: "WalletIntegrationTests",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: error.message]
            )
        }
    }

    private func invalidTransactionDataPresentationURL() throws -> URL {
        let transactionData = try JSONSerialization.data(withJSONObject: [
            "type": "unsupported",
            "credential_ids": ["pid"]
        ])
        let encodedTransactionData = transactionData.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
        let transactionDataParameter = try JSONSerialization.data(withJSONObject: [encodedTransactionData])
        let dcqlQuery = try JSONSerialization.data(withJSONObject: [
            "credentials": [[
                "id": "pid",
                "format": "dc+sd-jwt",
                "meta": [:]
            ]]
        ])
        var components = URLComponents()
        components.scheme = "openid4vp"
        components.host = "authorize"
        components.queryItems = [
            URLQueryItem(name: "client_id", value: "redirect_uri:https://verifier.example/callback"),
            URLQueryItem(name: "response_type", value: "vp_token"),
            URLQueryItem(name: "response_mode", value: "fragment"),
            URLQueryItem(name: "redirect_uri", value: "https://verifier.example/callback"),
            URLQueryItem(name: "nonce", value: "nonce"),
            URLQueryItem(name: "state", value: "state-123"),
            URLQueryItem(name: "dcql_query", value: String(decoding: dcqlQuery, as: UTF8.self)),
            URLQueryItem(name: "transaction_data", value: String(decoding: transactionDataParameter, as: UTF8.self))
        ]
        components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        return try XCTUnwrap(components.url)
    }

    private func receiveCredentialFromDemoIssuer2(scenarioID: String) async throws {
        let scenario = try demoScenario(scenarioID)
        let walletId = "ios-demo-receive-\(scenario.id)-\(UUID().uuidString)"

        let wallet = try await makeWallet(walletId: walletId)
        _ = try await initializeSigningIdentity(wallet)

        let offer = try await DemoBackend.shared.createOffer(scenario: scenario)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveIssuedCredentials(wallet: wallet, offerURL: offerURL)

        XCTAssertFalse(
            credentialIDs.isEmpty,
            "Should receive \(scenario.displayName) from public demo issuer2"
        )

        let credentials = try await wallet.credentials()
        try assertStoredCredentialDisplayData(scenario: scenario, credentials: credentials)
        let summaries = try await wallet.credentialSummaries()
        XCTAssertEqual(Set(summaries.map(\.id)), Set(credentialIDs))
        let summary = try XCTUnwrap(summaries.first)
        let expected = try XCTUnwrap(credentials.first { $0.id == summary.id })
        XCTAssertEqual(summary.format, expected.format)
        XCTAssertEqual(summary.issuer, expected.issuer)
        let detail = try await wallet.credential(id: summary.id)
        XCTAssertEqual(detail?.id, summary.id)
        XCTAssertTrue(detail?.credentialDataJSON == expected.credentialDataJSON, "Single read should return the stored payload")
        let missing = try await wallet.credential(id: UUID().uuidString)
        XCTAssertNil(missing)
    }

    private func receiveAndPresentDemoCredential(scenarioID: String) async throws {
        let scenario = try demoPresentationScenario(scenarioID)
        let walletId = "ios-demo-present-\(scenario.id)-\(UUID().uuidString)"

        let wallet = try await makeWallet(walletId: walletId)
        let bootstrapResult = try await initializeSigningIdentity(wallet)
        let did = bootstrapResult.did

        let offer = try await DemoBackend.shared.createOffer(scenario: scenario)
        let offerURL = try XCTUnwrap(URL(string: offer.offerUrl))
        let credentialIDs = try await receiveIssuedCredentials(wallet: wallet, offerURL: offerURL)
        XCTAssertFalse(
            credentialIDs.isEmpty,
            "Should receive \(scenario.displayName) from public demo issuer2"
        )

        let credentials = try await wallet.credentials()
        XCTAssertFalse(credentials.isEmpty, "Should have stored \(scenario.displayName) credentials")
        try assertStoredCredentialDisplayData(scenario: scenario, credentials: credentials)

        let session = try await DemoBackend.shared.createVerifierSession(scenario: scenario)
        let presentationURL = try XCTUnwrap(URL(string: session.authorizationRequestUri))
        guard case let .ready(preview) = try await wallet.previewPresentation(request: presentationURL) else {
            return XCTFail("Expected a presentation preview for the issued credential")
        }
        let selection = try XCTUnwrap(preview.credentialOptions.first { credentialIDs.contains($0.credential.id) }).selection
        let review = try await wallet.reviewPresentation(
            previewHandle: preview.previewHandle,
            selection: .init(credentials: [selection]),
            did: did
        )
        let presentResult = try await wallet.submitPresentation(review)

        assertTransmittedSuccess(
            presentResult,
            "public demo verifier2 presentation should succeed for \(scenario.displayName). Credentials: \(credentials), Result: \(presentResult)"
        )

        try await DemoBackend.shared.waitForVerifierSuccess(
            sessionID: session.sessionID,
            timeoutSeconds: verifierPollingTimeout
        )
    }

    private func demoScenario(_ id: String) throws -> DemoCredentialScenario {
        try XCTUnwrap(DemoBackend.scenarios.first { $0.id == id })
    }

    private func demoPresentationScenario(_ id: String) throws -> DemoCredentialScenario {
        try XCTUnwrap(DemoBackend.presentationScenarios.first { $0.id == id })
    }

    private func assertStoredCredentialDisplayData(
        scenario: DemoCredentialScenario,
        credentials: [Credential]
    ) throws {
        let credential = try XCTUnwrap(
            credentials.first { $0.format == scenario.format } ?? credentials.first,
            "\(scenario.displayName) should be present in wallet credentials"
        )
        XCTAssertEqual(credential.format, scenario.format, "\(scenario.displayName) should expose the expected format")

        let data = try XCTUnwrap(credential.credentialDataJSON.data(using: .utf8))
        let json = try JSONSerialization.jsonObject(with: data)
        XCTAssertTrue(
            containsAnyUserFacingClaim(json),
            "\(scenario.displayName) display data should include readable user-facing claims: \(credential.credentialDataJSON)"
        )

        if let object = json as? [String: Any] {
            XCTAssertTrue(
                object.keys.contains { $0 != "_sd" },
                "\(scenario.displayName) display data should not expose only selective-disclosure commitments"
            )
        }
    }

    private func containsAnyUserFacingClaim(_ value: Any) -> Bool {
        if let object = value as? [String: Any] {
            return object.keys.contains { userFacingClaimNames.contains(normalizedClaimName($0)) } ||
                object.values.contains { containsAnyUserFacingClaim($0) }
        }
        if let array = value as? [Any] {
            return array.contains { containsAnyUserFacingClaim($0) }
        }
        return false
    }

    private func normalizedClaimName(_ name: String) -> String {
        name.filter { $0.isLetter || $0.isNumber }.lowercased()
    }

    private var userFacingClaimNames: Set<String> {
        [
            "birthdate",
            "birthplace",
            "documentnumber",
            "familyname",
            "familynamebirth",
            "givenname",
            "nationality",
            "portrait",
            "residentcity",
            "residentcountry",
            "residentstate",
            "residentstreet",
        ]
    }
}

private enum WalletIntegrationError: Error {
    case unexpectedIssuanceOutcome
}

private struct PublicDemoIssuerMetadataTrustResolver: IssuerMetadataTrustResolver {
    func verify(compactJWT: String, expectedCredentialIssuer: String) async throws -> IssuerMetadataSigner {
        let signer = try DemoBackend.verifySignedIssuerMetadata(
            compactJWT: compactJWT,
            expectedCredentialIssuer: expectedCredentialIssuer
        )
        return IssuerMetadataSigner(
            keyID: signer.keyID,
            algorithm: signer.algorithm,
            trustType: .trustedIssuer
        )
    }
}

private actor RecordingWalletCredentialStore: WalletCredentialStore {
    private(set) var listCredentialsCalls = 0

    func credential(id: String) async throws -> StoredCredential? {
        nil
    }

    func credentials() async throws -> [StoredCredential] {
        listCredentialsCalls += 1
        return []
    }

    func addCredential(_ credential: StoredCredential) async throws {}

    func removeCredential(id: String) async throws -> Bool {
        false
    }
}

private struct ValueCredentialStore: WalletCredentialStore {
    let backing: RecordingWalletCredentialStore

    func credential(id: String) async throws -> StoredCredential? { try await backing.credential(id: id) }
    func credentials() async throws -> [StoredCredential] { try await backing.credentials() }
    func addCredential(_ credential: StoredCredential) async throws { try await backing.addCredential(credential) }
    func removeCredential(id: String) async throws -> Bool { try await backing.removeCredential(id: id) }
}

private actor RecordingDatabaseEncryptionKeyProvider: DatabaseEncryptionKeyProvider {
    private let key = DatabaseEncryptionKey(
        material: Data((0..<32).map { UInt8($0 + 1) })
    )
    private(set) var requestedKeys: [String] = []
    private(set) var deletedKeys: [String] = []

    func getOrCreateKey(walletID: String, databaseName: String) async throws -> DatabaseEncryptionKey {
        requestedKeys.append("\(walletID):\(databaseName)")
        return key
    }

    func deleteKey(walletID: String, databaseName: String) async throws {
        deletedKeys.append("\(walletID):\(databaseName)")
    }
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


final class WalletIdentityRecoveryIntegrationTests: XCTestCase {
    enum TestFailure: Error { case failed(String) }
    func testOrdinaryKeychainRecoveryPreservesOriginalIdentityAndIsolatesAliases() async throws {
        try await ordinaryKeychainRecovery(authorization: .none)
    }

    func testAuthenticatedOrdinaryKeychainRecoveryPreservesOriginalIdentity() async throws {
        guard ProcessInfo.processInfo.environment["WALLET_INTERACTIVE_KEY_TESTS"] == "1" else {
            throw XCTSkip("Requires an operator to approve temporary-key authentication prompts")
        }
        try await ordinaryKeychainRecovery(authorization: .deviceCredential(timeoutSeconds: 30))
    }

    private func ordinaryKeychainRecovery(authorization: WalletKeyUseAuthorizationPolicy) async throws {
        let provider = MemoryRecoveryFixture()
        let identityConfiguration = SigningIdentityConfiguration(authorization: .explicit(authorization),
            keychain: .init(accessibility: .whenUnlockedDeviceOnly), recoveryProviders: [provider], enableHolderDid: true)
        let original = try await Wallet(configuration: .init(walletID: "wal749-sdk-original-\(UUID())", signingIdentity: identityConfiguration))
        let originalService = await original.signingIdentity
        let destination = try await Wallet(configuration: .init(walletID: "wal749-sdk-destination-\(UUID())", signingIdentity: identityConfiguration))
        do {
            let options = try await originalService.creationOptions(intent: .recoverable)
            guard case .available(let recommended, let alternatives) = options else { throw TestFailure.failed("No recoverable native option") }
            let choices = [recommended] + alternatives
            XCTAssertFalse(choices.contains { $0.storage == .hardwareBacked }, "iOS must not offer recoverable Enclave keys")
            let option = try XCTUnwrap(choices.first { $0.storage == .nativeStorage })
            guard case .active(let created) = try await originalService.create(option) else { throw TestFailure.failed("Creation did not activate") }
            XCTAssertEqual(created.origin, .imported)
            XCTAssertEqual(created.securityLevel, .software)
            XCTAssertTrue(try XCTUnwrap(created.did).hasPrefix("did:jwk:"))
            let destinationService = await destination.signingIdentity
            let candidates = try await destinationService.discoverRecovery().candidates
            let candidate = try XCTUnwrap(candidates.first)
            let restoreOptions = try await destinationService.restorationOptions(candidate)
            let restore = try XCTUnwrap(restoreOptions.first { $0.storage == .nativeStorage })
            XCTAssertEqual(restore.keyID, created.keyID)
            XCTAssertEqual(restore.did, created.did)
            guard case .active(let restored) = try await destinationService.restore(restore) else { throw TestFailure.failed("Restore did not activate") }
            XCTAssertEqual(created.id, restored.id)
            XCTAssertEqual(created.keyID, restored.keyID)
            XCTAssertEqual(created.did, restored.did)
            XCTAssertEqual(created.publicJWK, restored.publicJWK)
            XCTAssertEqual(restored.origin, .imported)
            try await destination.deleteLocalData()
            guard case .active(let stillAvailable) = try await originalService.state() else { throw TestFailure.failed("Deleting destination affected original native alias") }
            XCTAssertEqual(stillAvailable.did, created.did)
            try await original.deleteLocalData()
        } catch {
            try? await destination.deleteLocalData()
            try? await original.deleteLocalData()
            throw error
        }
    }

    func testSecureEnclaveGenerationIsHardwareGeneratedAndNotRecoverable() async throws {
        #if targetEnvironment(simulator)
        throw XCTSkip("Secure Enclave generation requires a physical iPhone")
        #else
        let wallet = try await Wallet(configuration: .init(walletID: "wal749-sdk-enclave-\(UUID())",
            signingIdentity: .init(policy: .hardwareGenerated, authorization: .explicit(.none),
                            keychain: .init(accessibility: .whenUnlockedDeviceOnly))))
        do {
            let identities = await wallet.signingIdentity
            guard case .available(let option, _) = try await identities.creationOptions() else { throw TestFailure.failed("Hardware generation unavailable on attached iPhone") }
            XCTAssertEqual(option.storage, .hardwareBacked)
            guard case .active(let created) = try await identities.create(option) else { throw TestFailure.failed("Enclave creation failed") }
            XCTAssertEqual(created.origin, .generated)
            XCTAssertEqual(created.securityLevel, .secureEnclave)
            let backupOptions = try await identities.backupOptions(identityID: created.id)
            XCTAssertTrue(backupOptions.isEmpty)
            guard case .unavailable = try await identities.creationOptions(intent: .recoverable) else { throw TestFailure.failed("Enclave recovery must be unavailable") }
            try await wallet.deleteLocalData()
        } catch {
            try? await wallet.deleteLocalData()
            throw error
        }
        #endif
    }
}

/// Local, test-only transport. No record is sent to a cloud service.
private actor MemoryRecoveryFixture: IdentityRecoveryProvider {
    nonisolated let id = "local-test-fixture"
    nonisolated let displayName = "Local test fixture"
    private var records: [String: Data] = [:]
    func availability() async throws -> WalletRecoveryAvailability { .available(protection: .applicationEncrypted, scope: .custom) }
    func list() async throws -> [String] { Array(records.keys) }
    func store(recordID: String, data: Data) async throws -> WalletRecoveryReceipt {
        if let existing = records[recordID], existing != data { throw FixtureError.conflict }
        records[recordID] = data
        return .acceptedLocally
    }
    func retrieve(recordID: String) async throws -> Data? { records[recordID] }
    func delete(recordID: String) async throws -> WalletRecoveryReceipt { records[recordID] = nil; return .confirmedByProvider }
    enum FixtureError: Error { case conflict }
}

import XCTest
import WalletSDK

final class WalletIdentityBackupIntegrationTests: XCTestCase {
    enum TestFailure: Error { case unexpectedState }
    func testNativeRecoveryCanMoveProviderAfterLocalRecordIsDiscarded() async throws {
        let first = IdentityBackupMemoryProvider(id: "first")
        let second = IdentityBackupMemoryProvider(id: "second")
        let wallet = try await Wallet(configuration: .init(walletID: "wal749-review-\(UUID())",
            signingIdentity: .init(localRecoveryMaterial: .discardAfterConfirmation, authorization: .explicit(.none),
                            keychain: .init(), recoveryProviders: [first, second])))
        do {
            let service = await wallet.signingIdentity
            guard case .available(let recommended, let alternatives) = try await service.creationOptions(intent: .recoverable) else { throw TestFailure.unexpectedState }
            let option = try XCTUnwrap(([recommended] + alternatives).first { $0.storage == .nativeStorage && $0.providerID == "first" })
            guard case .active(let identity) = try await service.create(option) else { throw TestFailure.unexpectedState }
            let record = try await first.retrieve(recordID: identity.id)
            XCTAssertNotNil(record, "The original provider still has the valid record")
            let options = try await service.backupOptions(identityID: identity.id)
            let destination = try XCTUnwrap(options.first { $0.providerName == "second" })
            guard case .active(let backedUp) = try await service.backup(destination) else { throw TestFailure.unexpectedState }
            XCTAssertEqual(backedUp.publicJWK, identity.publicJWK)
            let copied = try await second.retrieve(recordID: identity.id)
            let retained = try await first.retrieve(recordID: identity.id)
            XCTAssertEqual(copied, record)
            XCTAssertEqual(retained, record, "Changing providers must not delete the original backup")
            try await assertRestores(identity, provider: second)
            try await wallet.deleteLocalData()
        } catch { try? await wallet.deleteLocalData(); throw error }
    }
    func testGeneratedOrdinaryKeychainKeyCanEnableBackupLater() async throws {
        let provider = IdentityBackupMemoryProvider(id: "export")
        let wallet = try await Wallet(configuration: .init(walletID: "wal749-review-\(UUID())",
            signingIdentity: .init(authorization: .explicit(.none), keychain: .init(), recoveryProviders: [provider], enableHolderDid: true)))
        do {
            let service = await wallet.signingIdentity
            guard case .available(let recommended, let alternatives) = try await service.creationOptions() else { throw TestFailure.unexpectedState }
            let option = try XCTUnwrap(([recommended] + alternatives).first { $0.storage == .nativeStorage })
            guard case .active(let identity) = try await service.create(option) else { throw TestFailure.unexpectedState }
            let options = try await service.backupOptions(identityID: identity.id)
            let backup = try XCTUnwrap(options.first)
            guard case .active(let backedUp) = try await service.backup(backup) else { throw TestFailure.unexpectedState }
            XCTAssertEqual(backedUp.publicJWK, identity.publicJWK)
            try await assertRestores(identity, provider: provider)
            try await wallet.deleteLocalData()
        } catch { try? await wallet.deleteLocalData(); throw error }
    }
    private func assertRestores(_ expected: SigningIdentity, provider: IdentityBackupMemoryProvider) async throws {
        let wallet = try await Wallet(configuration: .init(walletID: "wal749-backup-destination-\(UUID())",
            signingIdentity: .init(authorization: .explicit(.none), keychain: .init(), recoveryProviders: [provider])))
        do {
            let service = await wallet.signingIdentity
            let candidates = try await service.discoverRecovery().candidates
            let candidate = try XCTUnwrap(candidates.first)
            let options = try await service.restorationOptions(candidate)
            let option = try XCTUnwrap(options.first { $0.storage == .nativeStorage })
            guard case .active(let restored) = try await service.restore(option) else { throw TestFailure.unexpectedState }
            XCTAssertEqual(restored.id, expected.id)
            XCTAssertEqual(restored.keyID, expected.keyID)
            XCTAssertEqual(restored.did, expected.did)
            XCTAssertEqual(restored.publicJWK, expected.publicJWK)
            try await wallet.deleteLocalData()
        } catch { try? await wallet.deleteLocalData(); throw error }
    }
}
private actor IdentityBackupMemoryProvider: IdentityRecoveryProvider {
    nonisolated let id: String
    nonisolated var displayName: String { id }
    init(id: String) { self.id = id }
    private var records: [String: Data] = [:]
    func availability() async throws -> WalletRecoveryAvailability { .available(protection: .applicationEncrypted, scope: .custom) }
    func list() async throws -> [String] { Array(records.keys) }
    func store(recordID: String, data: Data) async throws -> WalletRecoveryReceipt {
        if let old = records[recordID], old != data { throw Error.conflict }
        records[recordID] = data
        return .acceptedLocally
    }
    func retrieve(recordID: String) async throws -> Data? { records[recordID] }
    func delete(recordID: String) async throws -> WalletRecoveryReceipt { records[recordID] = nil; return .confirmedByProvider }
    enum Error: Swift.Error { case conflict }
}
