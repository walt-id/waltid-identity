import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

extension WalletPersistence {
    func toKMPPersistence() -> WalletBridgePersistence {
        WalletBridgePersistence(
            databaseKeyProvider: databaseKeySource.toKMPDatabaseKeyProvider(),
            credentialStore: credentialStore.map { select in
                { id in KMPWalletCredentialStoreAdapter(store: select(id as String)) }
            },
            didStore: didStore.map { select in
                { id in KMPWalletDidStoreAdapter(store: select(id as String)) }
            }
        )
    }
}

private extension DatabaseKeySource {
    func toKMPDatabaseKeyProvider() -> WalletBridgeDatabaseEncryptionKeyProvider? {
        switch self {
        case .managed:
            return nil
        case let .provided(provider):
            return KMPDatabaseEncryptionKeyProviderAdapter(provider: provider)
        }
    }
}

private final class KMPDatabaseEncryptionKeyProviderAdapter: WalletBridgeDatabaseEncryptionKeyProvider, @unchecked Sendable {
    init(provider: any DatabaseEncryptionKeyProvider) {
        self.provider = provider
    }

    func __getOrCreateKey(walletId: String, databaseName: String) async throws -> WalletBridgeDatabaseEncryptionKey {
        let key = try await provider.getOrCreateKey(walletID: walletId, databaseName: databaseName)
        return WalletBridgeDatabaseEncryptionKey(
            keyId: key.keyID,
            material: key.material.toKotlinByteArray()
        )
    }

    func __deleteKey(walletId: String, databaseName: String) async throws {
        try await provider.deleteKey(walletID: walletId, databaseName: databaseName)
    }

    private let provider: any DatabaseEncryptionKeyProvider
}

private final class KMPWalletCredentialStoreAdapter: WalletBridgeCredentialStore, WalletBridgeStoreIdentity, @unchecked Sendable {
    let storageOwnerId: Int64

    init(store: any WalletCredentialStore) {
        self.store = store
        self.storageOwnerId = hostStoreID(store)
    }

    func __getCredential(id: String) async throws -> WalletBridgeStoredCredential? {
        try await store.credential(id: id)?.toKMPStoredCredential()
    }

    func __orderedCredentialIds() async throws -> [String] {
        try await store.credentialIDs()
    }

    func __listCredentials() async throws -> [WalletBridgeStoredCredential] {
        try await store.credentials().map { $0.toKMPStoredCredential() }
    }

    func __addCredential(entry: WalletBridgeStoredCredential) async throws {
        try await store.addCredential(entry.toSwiftStoredCredential())
    }

    func __removeCredential(id: String) async throws -> KotlinBoolean {
        KotlinBoolean(bool: try await store.removeCredential(id: id))
    }

    private let store: any WalletCredentialStore
}

private final class KMPWalletDidStoreAdapter: WalletBridgeDidStore, WalletBridgeStoreIdentity, @unchecked Sendable {
    let storageOwnerId: Int64

    init(store: any WalletDidStore) {
        self.store = store
        self.storageOwnerId = hostStoreID(store)
    }

    func __getDid(did: String) async throws -> WalletBridgeStoredDid? {
        try await store.did(id: did)?.toKMPStoredDid()
    }

    func __listDidStrings() async throws -> [String] {
        try await store.didStrings()
    }

    func __listDids() async throws -> [WalletBridgeStoredDid] {
        try await store.dids().map { $0.toKMPStoredDid() }
    }

    func __addDid(entry: WalletBridgeStoredDid) async throws {
        try await store.addDid(entry.toSwiftStoredDid())
    }

    func __removeDid(did: String) async throws -> KotlinBoolean {
        KotlinBoolean(bool: try await store.removeDid(id: did))
    }

    private let store: any WalletDidStore
}

private extension StoredCredential {
    func toKMPStoredCredential() -> WalletBridgeStoredCredential {
        WalletBridgeStoredCredential(
            id: id,
            serializedCredential: serializedCredential,
            format: format,
            label: label,
            addedAt: addedAt.map(formatWalletISO8601Date),
            metadataJson: metadataJSON,
            holderKeyBindingJson: holderKeyBindingJSON
        )
    }
}

private extension WalletBridgeStoredCredential {
    func toSwiftStoredCredential() -> StoredCredential {
        StoredCredential(
            id: id,
            serializedCredential: serializedCredential,
            format: format,
            label: label,
            addedAt: addedAt.flatMap(parseWalletISO8601Date),
            metadataJSON: metadataJson,
            holderKeyBindingJSON: holderKeyBindingJson
        )
    }
}

private extension StoredDid {
    func toKMPStoredDid() -> WalletBridgeStoredDid {
        WalletBridgeStoredDid(
            did: did,
            documentJson: documentJSON
        )
    }
}

private extension WalletBridgeStoredDid {
    func toSwiftStoredDid() -> StoredDid {
        StoredDid(
            did: did,
            documentJSON: documentJson
        )
    }
}

// The adapter retains the Swift store for the lease lifetime. Only its identity crosses into Kotlin.
private func hostStoreID(_ store: Any) -> Int64 {
    // Value-type adapters can share a backing store without exposing a reference identity.
    guard type(of: store) is AnyClass else { return 0 }
    return Int64(Int(bitPattern: ObjectIdentifier(store as AnyObject)))
}
#endif
