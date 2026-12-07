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
            DatabaseEncryptionKey(keyID: "test", material: bytes)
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

    func testMissingAndOlderUnscopedKeysLeaveTheDatabaseUntouched() async throws {
        let id = "legacy-\(UUID().uuidString)"
        let config = WalletConfiguration(walletID: id)
        let wallet = try await Wallet(configuration: config)
        let enrollment = try await wallet.setCredentialStatusMaintenance(.enabled)
        let binding = try XCTUnwrap(enrollment?.binding)
        try await wallet.close()
        let file = try sandboxFile(id)
        let original = try Data(contentsOf: file)
        let group = try XCTUnwrap(IdentityDocumentNamespace.nativeDemo.keychainAccessGroup)
        let bundle = try XCTUnwrap(Bundle.main.bundleIdentifier)
        let scoped = "app:\(bundle):wallet_\(id)"
        let legacy = "id.walt.wallet.database-key:\(id):wallet_\(id)"
        func rename(_ from: String, _ to: String) {
            let status = SecItemUpdate(keyQuery(from, group) as CFDictionary, [kSecAttrAccount: to] as CFDictionary)
            XCTAssertEqual(status, errSecSuccess)
        }

        rename(scoped, id)
        do {
            try await Wallet(configuration: config).close()
            XCTFail("A file without its key must not trigger creation")
        } catch WalletError.databaseKeyMissing { }

        rename(id, legacy)
        do {
            try await Wallet(configuration: config).close()
            XCTFail("An older record cannot establish which database owns it")
        } catch WalletError.invalidInput(let reason) {
            XCTAssertTrue(reason.contains("new wallet ID"))
        }
        let pass = try await Wallet.refreshDueStatusesForExistingWallet(binding: binding)
        XCTAssertEqual(pass, .ineligible)
        do {
            try await wallet.deleteLocalData()
            XCTFail("Erasing a closed handle must also reject the unscoped key")
        } catch WalletError.invalidInput { }
        XCTAssertTrue(try Data(contentsOf: file) == original)
        rename(legacy, scoped)
        try await wallet.deleteLocalData()
    }

    func testAmbiguousSandboxItemsAreNeitherSelectedNorErased() async throws {
        let id = "ambiguous-\(UUID().uuidString)"
        let config = WalletConfiguration(walletID: id)
        let wallet = try await Wallet(configuration: config)
        try await wallet.close()
        let shared = try XCTUnwrap(IdentityDocumentNamespace.nativeDemo.keychainAccessGroup)
        let bundle = try XCTUnwrap(Bundle.main.bundleIdentifier)
        let privateGroup = String(shared.prefix { $0 != "." }) + "." + bundle
        let duplicate = keyQuery("app:\(bundle):wallet_\(id)", privateGroup)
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
        return directory.appendingPathComponent("databases/wallet_\(id).db")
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
