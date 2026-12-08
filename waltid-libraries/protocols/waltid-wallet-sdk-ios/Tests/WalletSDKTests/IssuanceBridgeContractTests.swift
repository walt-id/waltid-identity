#if canImport(WalletCore) && os(iOS)
import XCTest
@preconcurrency import WalletCore
@testable import WalletSDK

final class IssuanceBridgeContractTests: XCTestCase {
    func testRequiredBridgeCollectionsRejectAnyIncompatibleElement() throws {
        XCTAssertEqual(try requiredBridgeArray(["one", "two"], of: String.self), ["one", "two"])
        XCTAssertThrowsError(try requiredBridgeArray(["one", 2] as [Any], of: String.self))
    }

    func testExplicitSelectionPreservesDatasetAndEveryHolderBinding() throws {
        let selection = try IssuanceCredentialSelection(
            configurationID: "identity",
            holders: .existing([.init(keyID: "first", did: "did:key:first"), .init(keyID: "second")]),
            credentialIdentifier: "dataset-a"
        )
        let core = try selection.toKMPSelection()
        XCTAssertEqual(core.credentialConfigurationId, "identity")
        XCTAssertEqual(core.credentialIdentifier, "dataset-a")
        XCTAssertEqual((core.holders as! WalletCore.IssuanceHoldersExisting).bindings.map(\.keyId), ["first", "second"])
        XCTAssertEqual((core.holders as! WalletCore.IssuanceHoldersExisting).bindings.map(\.did), ["did:key:first", nil])
    }

    func testGeneratedSelectionPreservesCountAndRejectsInvalidNativeCounts() throws {
        let selection = try IssuanceCredentialSelection(configurationID: "identity", holders: .newKeys(count: 2))
        let core = try selection.toKMPSelection()
        XCTAssertEqual((core.holders as! WalletCore.IssuanceHoldersNewKeys).count, 2)
        for count in [0, -1, Int.max] {
            XCTAssertThrowsError(try IssuanceCredentialSelection(configurationID: "identity", holders: .newKeys(count: count)).toKMPSelection())
        }
    }

    func testSelectionRejectsEmptyOrBlankBindingsBeforeCallingKotlin() {
        for holders in [IssuanceCredentialHolders.existing([]), .existing([.init(keyID: " ")]),
                        .existing([.init(keyID: "key", did: " ")])] {
            XCTAssertThrowsError(try IssuanceCredentialSelection(configurationID: "identity", holders: holders))
        }
        XCTAssertThrowsError(try IssuanceCredentialSelection(configurationID: " ", holders: .newKeys(count: 1)))
        XCTAssertThrowsError(try IssuanceCredentialSelection(
            configurationID: "identity",
            holders: .newKeys(count: 1),
            credentialIdentifier: " "
        ))
    }

    func testIssuerRejectionPreservesTheCoreOfferRetryDecision() throws {
        for canRetry in [false, true] {
            let core = Waltid_openid4vc_walletWalletIssuanceOutcomeFailed(sessionId: "session",
                error: .init(code: .issuerResponse, message: "Rejected", canRetryOffer: canRetry),
                storedCredentialIds: [], deferredCredentials: [], failure: nil)
            guard case let .failed(_, error, _, _) = try core.toSwiftIssuanceOutcome() else {
                return XCTFail("Expected an issuer rejection")
            }
            XCTAssertEqual(error.retry, canRetry ? .offer : nil)
        }
    }

    func testReceiptTrustDenialIsDistinctFromAnOrdinaryIssuerRejection() throws {
        for denied in [false, true] {
            let core = Waltid_openid4vc_walletWalletIssuanceOutcomeFailed(sessionId: "session",
                error: .init(code: .issuerResponse, message: "Rejected", canRetryOffer: false, issuerTrustFailed: denied),
                storedCredentialIds: [], deferredCredentials: [], failure: nil)
            guard case let .failed(_, error, _, _) = try core.toSwiftIssuanceOutcome() else {
                return XCTFail("Expected an issuer rejection")
            }
            XCTAssertEqual(error.code, denied ? .issuerTrust : .issuerResponse)
        }
    }

    func testIssuanceFailureReasonsPreserveRecoveryAndPartialProgress() throws {
        let codes: [(Waltid_openid4vc_walletWalletIssuanceErrorCode, IssuanceErrorCode)] = [
            (.network, .network), (.storage, .storage), (.authorizationFailed, .authorizationFailed),
            (.walletUnitRevoked, .walletUnitRevoked),
            (.remoteOutcomeUncertain, .remoteOutcomeUncertain), (.storageOutcomeUncertain, .storageOutcomeUncertain),
        ]
        let pending = Waltid_openid4vc_walletWalletIssuanceContinuation(id: "handle",
            credentialConfigurationId: nil, intervalSeconds: nil, credentialIdentifier: nil,
            status: .unresolved, displayMetadataJson: nil)
        for (coreCode, swiftCode) in codes {
            let core = Waltid_openid4vc_walletWalletIssuanceOutcomeFailed(sessionId: "session",
                error: .init(code: coreCode, message: "Retain this handle"), storedCredentialIds: ["stored"],
                deferredCredentials: [pending], failure: nil)
            guard case let .failed(_, error, stored, deferred) = try core.toSwiftIssuanceOutcome() else {
                return XCTFail("Expected an explicit failure outcome")
            }
            XCTAssertEqual(error.code, swiftCode)
            XCTAssertNil(error.retry)
            XCTAssertEqual(stored.map(\.id), ["stored"])
            XCTAssertEqual(deferred.map(\.id.rawValue), ["handle"])
        }
    }

    func testIssuerTrustRefusalAndUnavailableTrustKeepTheirOwnCodes() throws {
        let codes: [(Waltid_openid4vc_walletWalletIssuanceErrorCode, IssuanceErrorCode)] = [
            (.issuerNotTrusted, .issuerNotTrusted), (.issuerTrustUnavailable, .issuerTrustUnavailable),
        ]
        for (coreCode, swiftCode) in codes {
            let core = Waltid_openid4vc_walletWalletIssuanceOutcomeFailed(sessionId: "session",
                error: .init(code: coreCode, message: "No credentials from this issuer response were stored"),
                storedCredentialIds: [], deferredCredentials: [], failure: nil)
            guard case let .failed(_, error, stored, deferred) = try core.toSwiftIssuanceOutcome() else {
                return XCTFail("Expected an explicit failure outcome")
            }
            XCTAssertEqual(error.code, swiftCode)
            XCTAssertTrue(stored.isEmpty)
            XCTAssertTrue(deferred.isEmpty)
        }
    }

    func testConfiguredDeferredOutcomePreservesTheReleasedReference() throws {
        let pending = Waltid_openid4vc_walletWalletDeferredCredential(id: "pending",
            credentialConfigurationId: "identity", intervalSeconds: .init(longLong: 7), credentialIdentifier: "dataset-a")
        let core = Waltid_openid4vc_walletWalletIssuanceOutcomeDeferred(sessionId: "session",
            storedCredentialIds: ["stored"], credentials: [pending],
            storedTargets: ["stored": .init(credentialConfigurationId: "identity", credentialIdentifier: "another-dataset")])
        guard case let .deferred(session, stored, handles) = try core.toSwiftIssuanceOutcome() else {
            return XCTFail("Expected configured deferred issuance")
        }
        XCTAssertEqual(session, IssuanceSessionID(rawValue: "session"))
        XCTAssertEqual(stored, [.init(id: "stored", target: .init(configurationID: "identity", credentialIdentifier: "another-dataset"))])
        XCTAssertEqual(handles, [.init(id: .init(rawValue: "pending")!, credentialConfigurationID: "identity", intervalSeconds: 7,
            credentialIdentifier: "dataset-a")])
    }

    func testListingDistinguishesTheOfferOwnerAndAnUnsavedCheckpoint() throws {
        let core = Waltid_openid4vc_walletWalletIssuanceContinuation(
            id: "delivery", credentialConfigurationId: "identity", intervalSeconds: nil,
            credentialIdentifier: "dataset", status: .awaitingLocalSave, displayMetadataJson: nil,
            retention: .init(sessionId: "offer", persisted: false))
        let listed = try core.toSwiftDeferredCredential()
        XCTAssertEqual(listed.retention?.sessionID?.rawValue, "offer")
        XCTAssertEqual(listed.retention?.persisted, false)
        XCTAssertEqual(listed.id.rawValue, "delivery")
    }

    func testLocalStorageHandlePreservesAnUnknownConfiguration() throws {
        let pending = Waltid_openid4vc_walletWalletIssuanceContinuation(id: "local-save",
            credentialConfigurationId: nil, intervalSeconds: nil, credentialIdentifier: nil,
            status: .unresolved, displayMetadataJson: nil)
        let core = Waltid_openid4vc_walletWalletIssuanceOutcomeFailed(sessionId: "session",
            error: .init(code: .storage, message: "Retry local storage"), storedCredentialIds: [],
            deferredCredentials: [pending], failure: nil)
        guard case let .failed(_, _, _, handles) = try core.toSwiftIssuanceOutcome() else {
            return XCTFail("Expected local save recovery")
        }
        XCTAssertEqual(handles.map(\.id.rawValue), ["local-save"])
        XCTAssertNil(handles.first?.credentialConfigurationID)
        XCTAssertNil(handles.first?.credentialIdentifier)
    }

    func testEveryFailureStageRetainsStoredIdsDeferredHandlesAndUnattemptedTargets() throws {
        let stages: [(Waltid_openid4vc_walletCredentialIssuanceStage, IssuanceFailureStage)] = [
            (.proof, .proof), (.request, .request), (.response, .response), (.storage, .storage), (.observer, .observer),
        ]
        let pending = Waltid_openid4vc_walletWalletIssuanceContinuation(id: "handle",
            credentialConfigurationId: "identity", intervalSeconds: .init(longLong: 7), credentialIdentifier: "dataset-a",
            status: .unresolved, displayMetadataJson: nil)
        let stopped = Waltid_openid4vci_walletCredentialIssuanceTarget(credentialConfigurationId: "identity", credentialIdentifier: "dataset-b")
        let unattempted = Waltid_openid4vci_walletCredentialIssuanceTarget(credentialConfigurationId: "identity", credentialIdentifier: "dataset-c")
        for (coreStage, swiftStage) in stages {
            let core = Waltid_openid4vc_walletWalletIssuanceOutcomeFailed(sessionId: "session",
                error: .init(code: .issuerResponse, message: "Issuance stopped"), storedCredentialIds: ["stored"],
                deferredCredentials: [pending], failure: .init(target: stopped, stage: coreStage, notAttempted: [unattempted]))
            guard case let .failed(session, error, stored, deferred) = try core.toSwiftIssuanceOutcome() else {
                return XCTFail("Expected failure with retained progress")
            }
            XCTAssertEqual(session, IssuanceSessionID(rawValue: "session"))
            XCTAssertEqual(stored.map(\.id), ["stored"])
            XCTAssertEqual(deferred, [.init(id: .init(rawValue: "handle")!, credentialConfigurationID: "identity", intervalSeconds: 7,
                credentialIdentifier: "dataset-a")])
            XCTAssertEqual(error.targetFailure?.stage, swiftStage)
            XCTAssertEqual(error.targetFailure?.target.credentialIdentifier, "dataset-b")
            XCTAssertEqual(error.targetFailure?.notAttempted.map(\.credentialIdentifier), ["dataset-c"])
        }
    }
}
#endif
