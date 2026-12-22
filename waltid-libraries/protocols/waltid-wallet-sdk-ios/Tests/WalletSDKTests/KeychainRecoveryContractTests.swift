#if os(iOS) && WALLET_SDK_APP_HOST_TESTS
import Foundation
import XCTest
import WalletSDK
import WalletSDKKeychainRecovery

/// Mirrors the Kotlin Keychain adapter contract using the same record bytes and namespace rules.
final class KeychainRecoveryContractTests: XCTestCase {
    func testInvalidRecoveryNamespacesAndAccessGroupsAreRecoverable() {
        for namespace in ["", "invalid/name", "trailing\n", String(repeating: "a", count: 65)] {
            XCTAssertThrowsError(try KeychainIdentityRecovery(namespace: namespace, accessGroup: "test.group"))
        }
        for group in ["", " ", "*", "prefix.*"] {
            XCTAssertThrowsError(try KeychainIdentityRecovery(namespace: "valid", accessGroup: group))
        }
    }

    func testCompatibleAccessibilityClassesPreserveTheRecordContract() async throws {
        let group = try XCTUnwrap(Bundle.main.object(forInfoDictionaryKey: "WALTKeychainAccessGroup") as? String)
        let bundleID = try XCTUnwrap(Bundle.main.bundleIdentifier)
        let privateGroup = String(group.prefix { $0 != "." }) + "." + bundleID
        for accessibility: SynchronizableKeychainAccessibility in [.whenUnlocked, .afterFirstUnlock] {
            let namespace = "contract-\(UUID())"
            let provider = try KeychainIdentityRecovery(namespace: namespace, accessGroup: group, accessibility: accessibility)
            let isolated = try KeychainIdentityRecovery(namespace: namespace, accessGroup: privateGroup)
            let recordID = "record-1"
            let data = Data("synthetic-parity-fixture".utf8)
            do {
                XCTAssertEqual(provider.id, "keychain:\(group):\(namespace)")
                XCTAssertNotEqual(provider.id, isolated.id)
                let first = try await provider.store(recordID: recordID, data: data)
                let repeated = try await provider.store(recordID: recordID, data: data)
                XCTAssertEqual(first, .acceptedLocally)
                XCTAssertEqual(repeated, .acceptedLocally)
                let ids = try await provider.list()
                XCTAssertEqual(ids, [recordID])
                let unrelated = try await isolated.retrieve(recordID: recordID)
                XCTAssertNil(unrelated)
                _ = try await isolated.store(recordID: recordID, data: Data([2]))
                let scoped = try await provider.list()
                XCTAssertEqual(scoped, [recordID])
                let changed = try KeychainIdentityRecovery(namespace: namespace, accessGroup: group,
                    accessibility: accessibility == .whenUnlocked ? .afterFirstUnlock : .whenUnlocked)
                XCTAssertEqual(changed.id, provider.id)
                guard case .available(_, _, _, let originalPolicy) = try await provider.availability(),
                      case .available(_, _, _, let changedPolicy) = try await changed.availability() else {
                    return XCTFail("The entitled test host must expose both Keychain choices")
                }
                XCTAssertNotEqual(originalPolicy, changedPolicy)
                do {
                    _ = try await changed.store(recordID: recordID, data: data)
                    XCTFail("An identical record with different accessibility must conflict")
                } catch let error as IdentityProviderError { XCTAssertEqual(error, .conflict) }
                let reopened = try KeychainIdentityRecovery(namespace: namespace, accessGroup: group, accessibility: accessibility)
                let restored = try await reopened.retrieve(recordID: recordID)
                XCTAssertEqual(restored, data)
                do {
                    _ = try await provider.store(recordID: recordID, data: Data([1]))
                    XCTFail("Different data must not replace an existing record")
                } catch let error as IdentityProviderError { XCTAssertEqual(error, .conflict) }
                let retained = try await reopened.retrieve(recordID: recordID)
                XCTAssertEqual(retained, data)
                _ = try await provider.delete(recordID: recordID)
                _ = try await provider.delete(recordID: recordID)
                let removed = try await reopened.retrieve(recordID: recordID)
                XCTAssertNil(removed)
                let peer = try await isolated.retrieve(recordID: recordID)
                XCTAssertEqual(peer, Data([2]))
                _ = try await isolated.delete(recordID: recordID)
            } catch {
                _ = try? await provider.delete(recordID: recordID)
                _ = try? await isolated.delete(recordID: recordID)
                throw error
            }
        }
    }
}
#endif
