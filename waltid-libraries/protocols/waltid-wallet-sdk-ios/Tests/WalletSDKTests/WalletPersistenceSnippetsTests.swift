#if !os(iOS) || WALLET_SDK_APP_HOST_TESTS
import Foundation
import XCTest
@testable import WalletSDK
#if canImport(WalletCore) && os(iOS)
import class WalletCore.WalletBridgeStoredCredential
#endif

final class WalletPersistenceSnippetsTests: XCTestCase {
    // The examples share an app wallet ID but demonstrate incompatible database-key owners.
    // Remove each example's database and key before the next one opens that same wallet.
    private func deleteAfterTest(_ wallet: Wallet) {
        #if os(iOS)
        addTeardownBlock { try await wallet.deleteLocalData() }
        #endif
    }

    #if canImport(WalletCore) && os(iOS)
    func testCustomSwiftStoreReturnsTheOpaqueHolderBindingThroughANewAdapter() async throws {
        let personal = AppCredentialStore()
        let work = AppCredentialStore()
        let persistence = WalletPersistence(credentialStore: { $0 == "personal" ? personal : work })
        let writer = try XCTUnwrap(persistence.toKMPPersistence().credentialStore)("personal")
        let binding = #"{"schemaVersion":1,"keyReference":"fixture"}"#
        try await writer.addCredential(entry: WalletBridgeStoredCredential(
            id: "mdoc", serializedCredential: "fixture", format: "mso_mdoc", label: nil,
            addedAt: nil, metadataJson: nil, holderKeyBindingJson: binding
        ))
        let select = try XCTUnwrap(persistence.toKMPPersistence().credentialStore)
        let unrelated = try await select("work").listCredentials()
        XCTAssertTrue(unrelated.isEmpty)
        let reader = select("personal")
        let row = try await reader.getCredential(id: "mdoc")
        XCTAssertEqual(row?.holderKeyBindingJson, binding)
        let rows = try await reader.listCredentials()
        XCTAssertEqual(rows.first?.holderKeyBindingJson, binding)
    }

    func testErasureRetriesByIDWhenPayloadsAreUnreadable() async throws {
        let credentials = AppCredentialStore(failAfterRemoval: true)
        let dids = AppDidStore()
        let wallet = try await Wallet(configuration: .init(
            walletID: "erase-by-id-\(UUID())",
            persistence: WalletPersistence(credentialStore: { _ in credentials }, didStore: { _ in dids })
        ))
        try await credentials.addCredential(.init(
            id: "broken", serializedCredential: "damaged", format: "mso_mdoc", holderKeyBindingJSON: "{"
        ))
        try await dids.addDid(.init(did: "did:example:broken", documentJSON: "{"))
        try await dids.addDid(.init(did: "did:example:other", documentJSON: "{}"))

        do {
            try await wallet.deleteLocalData()
            XCTFail("The store failed after removing the credential")
        } catch is WalletError { }
        let remaining = try await credentials.credentialIDs()
        XCTAssertTrue(remaining.isEmpty)
        let pending = try await dids.didStrings()
        XCTAssertEqual(Set(pending), ["did:example:broken", "did:example:other"])

        try await wallet.deleteLocalData()
        let erased = try await dids.didStrings()
        XCTAssertTrue(erased.isEmpty)
    }

    func testHistoryCursorBelongsToTheSelectedFilter() async throws {
        let store = AppCredentialStore()
        let wallet = try await Wallet(configuration: .init(
            walletID: "history-pages-\(UUID())",
            persistence: WalletPersistence(credentialStore: { _ in store })
        ))
        deleteAfterTest(wallet)
        for id in ["first", "second"] {
            try await store.addCredential(.init(id: id, serializedCredential: "damaged", format: "mso_mdoc"))
            _ = try await wallet.deleteCredential(id: id)
        }
        let first = try await wallet.historyPage(type: "CredentialDeletion", limit: 1)
        let cursor = try XCTUnwrap(first.nextCursor)
        let second = try await wallet.historyPage(type: "CredentialDeletion", cursor: cursor, limit: 100)
        XCTAssertEqual(second.entries.count, 1)
        XCTAssertNotEqual(first.entries.first?.id, second.entries.first?.id)
        do {
            _ = try await wallet.historyPage(type: "Presentation", cursor: cursor)
            XCTFail("Accepted a cursor from another filter")
        } catch WalletError.invalidInput {}
        for size in [0, 101, Int.max] {
            do {
                _ = try await wallet.historyPage(limit: size)
                XCTFail("Accepted invalid page size")
            } catch WalletError.invalidInput {}
        }
    }

    func testReadAndRegistrationRetryAfterTheStoreFailsFollowingRemoval() async throws {
        let store = AppCredentialStore(failAfterRemoval: true)
        let wallet = try await Wallet(configuration: .init(
            walletID: "delete-interrupted-\(UUID())",
            persistence: WalletPersistence(credentialStore: { _ in store }),
            registersDigitalCredentials: true
        ))
        deleteAfterTest(wallet)
        // Removing by ID does not require decoding the stored payload.
        try await store.addCredential(.init(id: "row", serializedCredential: "damaged", format: "mso_mdoc"))
        do {
            _ = try await wallet.deleteCredential(id: "row")
            XCTFail("Expected the interrupted write to have no Boolean result")
        } catch WalletError.storage(let message) {
            XCTAssertEqual(message, "Could not access the wallet credential store.")
        }
        let current = try await wallet.credential(id: "row")
        XCTAssertNil(current)
        // Reconcile the interrupted host write without repeating the removal.
        _ = try await wallet.pendingMigrationRestores()
        let deletions = try await wallet.historyPage(type: "CredentialDeletion")
        XCTAssertEqual(deletions.entries.count, 1)
        let deletion = try XCTUnwrap(deletions.entries.first)
        XCTAssertEqual(deletion.outcome, .completed)
        XCTAssertEqual(deletion.provenance, .wallet)
        let filters = try await wallet.historyFilters
        XCTAssertEqual(filters.prefix(2).map { $0.type }, ["Presentation", "CredentialIssuance"])
        XCTAssertTrue(filters.contains { $0.type == deletion.type })
        let entry = try await wallet.historyEntry(id: deletion.id)
        XCTAssertEqual(entry?.entry.facts?.outcome, deletion.outcome)
        let removed = try await wallet.historyCredential(entryID: deletion.id, credentialID: "row")
        XCTAssertNil(removed)
        let registration = try await wallet.refreshDigitalCredentialRegistration()
        guard case .unavailable = registration else { return XCTFail("The App Group is still unavailable") }
    }

    func testRegistrationRetryReportsMissingAppGroup() async throws {
        let wallet = try await Wallet(configuration: .init(walletID: "test-registry-retry", registersDigitalCredentials: true))
        deleteAfterTest(wallet)
        let result = try await wallet.refreshDigitalCredentialRegistration()
        guard case let .unavailable(reason) = result else { return XCTFail("Expected unavailable registration") }
        XCTAssertTrue(reason.contains("App Group"))
        let withdrawal = try await wallet.withdrawDigitalCredentialRegistration()
        XCTAssertEqual(withdrawal, result)
    }
    #endif

    func testProvidedDatabaseKeySnippetCompiles() async throws {
        // doc-snippet:start swift-provided-database-key
        struct KMSDatabaseKeyProvider: DatabaseEncryptionKeyProvider {
            func getOrCreateKey(walletID: String, databaseName: String) async throws -> DatabaseEncryptionKey {
                let keyData = try await loadOrCreateKeyData(walletID: walletID, databaseName: databaseName)
                return DatabaseEncryptionKey(material: keyData)
            }

            func deleteKey(walletID: String, databaseName: String) async throws {
                try await deleteKeyData(walletID: walletID, databaseName: databaseName)
            }
        }

        let wallet = try await Wallet(
            configuration: WalletConfiguration(
                walletID: "consumer-wallet",
                persistence: WalletPersistence(
                    databaseKeySource: .provided(KMSDatabaseKeyProvider())
                )
            )
        )
        // doc-snippet:end swift-provided-database-key

        deleteAfterTest(wallet)
        let configuration = await wallet.configuration
        XCTAssertTrue(configuration.persistence.databaseKeySource.isProvided)
    }

    func testCustomCredentialStoreSnippetCompiles() async throws {
        // doc-snippet:start swift-custom-credential-store
        let wallet = try await Wallet(
            configuration: WalletConfiguration(
                walletID: "consumer-wallet",
                persistence: WalletPersistence(
                    credentialStore: { appStores.credentials(for: $0) }
                )
            )
        )
        // doc-snippet:end swift-custom-credential-store

        deleteAfterTest(wallet)
        let configuration = await wallet.configuration
        XCTAssertNotNil(configuration.persistence.credentialStore)
    }

    func testCredentialAndDidStoreOverridesSnippetCompiles() async throws {
        // doc-snippet:start swift-credential-and-did-overrides
        let wallet = try await Wallet(
            configuration: WalletConfiguration(
                walletID: "consumer-wallet",
                persistence: WalletPersistence(
                    credentialStore: { appStores.credentials(for: $0) },
                    didStore: { appStores.dids(for: $0) }
                )
            )
        )
        // doc-snippet:end swift-credential-and-did-overrides

        deleteAfterTest(wallet)
        let configuration = await wallet.configuration
        XCTAssertNotNil(configuration.persistence.credentialStore)
        XCTAssertNotNil(configuration.persistence.didStore)
    }

    func testCombinedProvidedDatabaseKeyAndOverridesSnippetCompiles() async throws {
        let wallet = try await Wallet(
            configuration: WalletConfiguration(
                walletID: "consumer-wallet",
                persistence: WalletPersistence(
                    databaseKeySource: .provided(KMSDatabaseKeyProvider()),
                    credentialStore: { appStores.credentials(for: $0) },
                    didStore: { appStores.dids(for: $0) }
                )
            )
        )

        deleteAfterTest(wallet)
        let configuration = await wallet.configuration
        XCTAssertTrue(configuration.persistence.databaseKeySource.isProvided)
        XCTAssertNotNil(configuration.persistence.credentialStore)
        XCTAssertNotNil(configuration.persistence.didStore)
    }
}

private struct KMSDatabaseKeyProvider: DatabaseEncryptionKeyProvider {
    func getOrCreateKey(walletID: String, databaseName: String) async throws -> DatabaseEncryptionKey {
        let keyData = try await loadOrCreateKeyData(walletID: walletID, databaseName: databaseName)
        return DatabaseEncryptionKey(material: keyData)
    }

    func deleteKey(walletID: String, databaseName: String) async throws {
        try await deleteKeyData(walletID: walletID, databaseName: databaseName)
    }
}

private let appStores = AppStores()

private struct AppStores: Sendable {
    private let credentials = AppCredentialStore()
    private let dids = AppDidStore()

    func credentials(for walletID: String) -> AppCredentialStore {
        precondition(walletID == "consumer-wallet")
        return credentials
    }

    func dids(for walletID: String) -> AppDidStore {
        precondition(walletID == "consumer-wallet")
        return dids
    }
}

private actor AppCredentialStore: WalletCredentialStore {
    private var entries: [String: StoredCredential] = [:]
    private let failAfterRemoval: Bool

    init(failAfterRemoval: Bool = false) {
        self.failAfterRemoval = failAfterRemoval
    }

    func credential(id: String) async throws -> StoredCredential? {
        entries[id]
    }

    func credentials() async throws -> [StoredCredential] {
        Array(entries.values)
    }

    func addCredential(_ credential: StoredCredential) async throws {
        entries[credential.id] = credential
    }

    func removeCredential(id: String) async throws -> Bool {
        guard entries.removeValue(forKey: id) != nil else { return false }
        if failAfterRemoval { throw CocoaError(.fileWriteUnknown) }
        return true
    }
}

private actor AppDidStore: WalletDidStore {
    private var entries: [String: StoredDid] = [:]

    func did(id: String) async throws -> StoredDid? {
        entries[id]
    }

    func dids() async throws -> [StoredDid] {
        Array(entries.values)
    }

    func addDid(_ did: StoredDid) async throws {
        entries[did.id] = did
    }

    func removeDid(id: String) async throws -> Bool {
        entries.removeValue(forKey: id) != nil
    }
}

private func loadOrCreateKeyData(walletID: String, databaseName: String) async throws -> Data {
    precondition(!walletID.isEmpty)
    precondition(!databaseName.isEmpty)
    return Data(repeating: 7, count: 32)
}

private func deleteKeyData(walletID: String, databaseName: String) async throws {
    precondition(!walletID.isEmpty)
    precondition(!databaseName.isEmpty)
}

private extension DatabaseKeySource {
    var isProvided: Bool {
        switch self {
        case .managed:
            return false
        case .provided:
            return true
        }
    }
}

#endif
