import Security
import WalletDemoIdentityDocumentSupport
import WalletSDK
import XCTest

/// Proves the native demo's shared wallet configuration is the one its provider extension resolves.
///
/// This runs in the host app's process, which carries the same App Group and Keychain entitlements as
/// the extension, so the shared assertions exercise the real entitlement configuration rather than a
/// stand-in. It does not run a second process: whether the extension is *entitled* to reach what is
/// found here is decided by the built entitlements, which
/// `.github/scripts/mobile-ci/verify-ios-identity-document-provider.sh` asserts on the built products,
/// and finally by acceptance on a physical device.
final class SharedWalletConfigurationTests: XCTestCase {
    private struct FixedKey: DatabaseEncryptionKeyProvider {
        let bytes: Data
        func getOrCreateKey(walletID: String, databaseName: String) async throws -> DatabaseEncryptionKey {
            DatabaseEncryptionKey(material: bytes)
        }
        func deleteKey(walletID: String, databaseName: String) async throws {}
    }

    func testPrivateAndSharedDatabasesSurviveErasingTheOtherWallet() async throws {
        for sharedFirst in [false, true] {
            let id = "container-\(UUID().uuidString)"
            let shared = try IdentityDocumentNamespace.nativeDemo.walletConfiguration(walletID: id)
            let personal = WalletConfiguration(walletID: id)
            let survivor = sharedFirst ? shared : personal
            let first = try await Wallet(configuration: survivor)
            let enrollment = try await first.setCredentialStatusMaintenance(.enabled)
            let binding = try XCTUnwrap(enrollment?.binding)
            try await first.close()

            let other = try await Wallet(configuration: sharedFirst ? personal : shared)
            try await other.deleteLocalData()
            let pass = try await Wallet.refreshDueStatusesForExistingWallet(
                binding: binding, crossProcessAccess: survivor.crossProcessAccess
            )
            XCTAssertEqual(pass, .finished(checked: 0, unchanged: 0, remaining: 0))
            let reopened = try await Wallet(configuration: survivor)
            let restored = try await reopened.credentialStatusMaintenanceEnrollment()
            XCTAssertEqual(restored?.binding, binding)
            try await reopened.deleteLocalData()
        }
    }

    func testMissingKeysLeaveTheDatabaseUntouched() async throws {
        let id = "missing-\(UUID().uuidString)"
        let config = WalletConfiguration(walletID: id)
        let wallet = try await Wallet(configuration: config)
        let enrollment = try await wallet.setCredentialStatusMaintenance(.enabled)
        let binding = try XCTUnwrap(enrollment?.binding)
        try await wallet.close()
        let file = try sandboxFile(id)
        let original = try Data(contentsOf: file)
        let group = try XCTUnwrap(IdentityDocumentNamespace.nativeDemo.keychainAccessGroup)
        let bundle = try XCTUnwrap(Bundle.main.bundleIdentifier)
        let scoped = "v1:app:\(bundle):wallet-\(id)"
        func rename(_ from: String, _ to: String) {
            let status = SecItemUpdate(keyQuery(from, group) as CFDictionary, [kSecAttrAccount: to] as CFDictionary)
            XCTAssertEqual(status, errSecSuccess)
        }

        rename(scoped, id)
        do {
            try await Wallet(configuration: config).close()
            XCTFail("A file without its key must not trigger creation")
        } catch WalletError.databaseKeyMissing { }

        let pass = try await Wallet.refreshDueStatusesForExistingWallet(binding: binding)
        XCTAssertEqual(pass, .ineligible)
        do {
            try await wallet.deleteLocalData()
            XCTFail("Erasing a closed handle must also require the original key")
        } catch WalletError.databaseKeyMissing { }
        XCTAssertTrue(try Data(contentsOf: file) == original)
        rename(id, scoped)
        try await wallet.deleteLocalData()
    }

    func testErasingAFreshWalletPreservesAKeyLeftByAPreviewInstallation() async throws {
        let id = "preview-\(UUID().uuidString)"
        let group = try XCTUnwrap(IdentityDocumentNamespace.nativeDemo.keychainAccessGroup)
        let bundle = try XCTUnwrap(Bundle.main.bundleIdentifier)
        let accounts = ["app:\(bundle):wallet_\(id)", "id.walt.wallet.database-key:\(id):wallet_\(id)"]
        let previewFile = try sandboxFile(id).deletingLastPathComponent().appendingPathComponent("wallet_\(id).db")
        try FileManager.default.createDirectory(at: previewFile.deletingLastPathComponent(), withIntermediateDirectories: true)
        let original = Data("preview".utf8)
        try original.write(to: previewFile, options: .withoutOverwriting)
        defer { try? FileManager.default.removeItem(at: previewFile) }
        let previews = accounts.map { keyQuery($0, group) }
        let current = keyQuery("v1:app:\(bundle):wallet-\(id)", group)
        let bytes = Data(repeating: 19, count: 32)
        defer { for preview in previews { SecItemDelete(preview as CFDictionary) } }
        for preview in previews {
            var insert = preview
            insert[kSecValueData] = bytes
            XCTAssertEqual(SecItemAdd(insert as CFDictionary, nil), errSecSuccess)
        }

        func read(_ key: [CFString: Any]) throws -> Data {
            var query = key
            query[kSecReturnData] = true
            var item: CFTypeRef?
            XCTAssertEqual(SecItemCopyMatching(query as CFDictionary, &item), errSecSuccess)
            return try XCTUnwrap(item as? Data)
        }

        let wallet = try await Wallet(configuration: WalletConfiguration(walletID: id))
        XCTAssertFalse(try read(current) == bytes, "Opening a fresh wallet must generate its own key")
        try await wallet.deleteLocalData()
        XCTAssertEqual(SecItemCopyMatching(current as CFDictionary, nil), errSecItemNotFound)
        for preview in previews { XCTAssertTrue(try read(preview) == bytes) }
        XCTAssertEqual(try Data(contentsOf: previewFile), original)
    }

    func testAmbiguousSandboxItemsAreNeitherSelectedNorErased() async throws {
        let id = "ambiguous-\(UUID().uuidString)"
        let config = WalletConfiguration(walletID: id)
        let wallet = try await Wallet(configuration: config)
        try await wallet.close()
        let shared = try XCTUnwrap(IdentityDocumentNamespace.nativeDemo.keychainAccessGroup)
        let bundle = try XCTUnwrap(Bundle.main.bundleIdentifier)
        let privateGroup = String(shared.prefix { $0 != "." }) + "." + bundle
        let duplicate = keyQuery("v1:app:\(bundle):wallet-\(id)", privateGroup)
        var insert = duplicate
        insert[kSecValueData] = Data(repeating: 19, count: 32)
        XCTAssertEqual(SecItemAdd(insert as CFDictionary, nil), errSecSuccess)
        do {
            try await Wallet(configuration: config).close()
            XCTFail("Ambiguous sandbox keys must block opening")
        } catch WalletError.databaseUnlockFailed { }
        do {
            try await wallet.deleteLocalData()
            XCTFail("Ambiguous sandbox keys must block erasure")
        } catch WalletError.databaseUnlockFailed { }
        XCTAssertEqual(SecItemDelete(duplicate as CFDictionary), errSecSuccess)
        try await wallet.deleteLocalData()
    }

    func testEmptyProvidedDatabaseKeyFailsBeforeOpeningTheFile() async throws {
        let id = "empty-\(UUID().uuidString)"
        let config = WalletConfiguration(walletID: id, persistence: .init(databaseKeySource: .provided(FixedKey(bytes: Data()))))
        let file = try sandboxFile(id)
        do {
            try await Wallet(configuration: config).close()
            XCTFail("Empty key opened the database")
        } catch WalletError.invalidInput(let message) {
            XCTAssertTrue(message.contains("empty"))
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
    }

    private func sandboxFile(_ id: String) throws -> URL {
        let directory = try XCTUnwrap(FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first)
        return directory.appendingPathComponent("databases/wallet-\(id).db")
    }

    private func keyQuery(_ account: String, _ group: String) -> [CFString: Any] {
        [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: "id.walt.wallet.database-key",
            kSecAttrAccount: account,
            kSecAttrAccessGroup: group,
            kSecAttrAccessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        ]
    }

    func testRecoveryRuntimeShipsInsideTheAppBundle() throws {
        // Simulator runs can resolve an unembedded framework from DerivedData; devices cannot.
        let frameworks = try XCTUnwrap(Bundle.main.privateFrameworksURL)
        let runtime = frameworks.appendingPathComponent(
            "WalletSDKKeychainRecovery.framework/WalletSDKKeychainRecovery"
        )
        XCTAssertTrue(FileManager.default.fileExists(atPath: runtime.path), "Missing embedded recovery runtime")
    }

    func testNativeDemoNamespaceMatchesTheIdentifiersBothBundlesAreEntitledTo() throws {
        try assertNamespaceMatchesTheEntitledIdentifiers(
            namespace: .nativeDemo,
            appGroupIdentifier: "group.id.walt.wallet.native",
            keychainAccessGroupSuffix: "id.walt.wallet.native.shared"
        )
    }

    func testNativeDemoProviderWalletReopensTheHostAppsStateAndSigningKey() async throws {
        try await assertWalletReopensSharedStateAndSigningKey(
            namespace: .nativeDemo,
            walletID: "native-shared-configuration-\(UUID().uuidString)"
        )
    }

    func testNativeDemoProviderResolvesThePublishedWalletIDRatherThanAssumingDefault() async throws {
        try await assertProviderResolvesThePublishedWalletID(
            namespace: .nativeDemo,
            walletID: "native-published-wallet-\(UUID().uuidString)"
        )
    }
}
