#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

final class KMPHostWalletStore: WalletCore.HostWalletStore, @unchecked Sendable {
    private let store: any HostWalletStore
    init(_ store: any HostWalletStore) { self.store = store }

    func __open(walletId: String) async throws -> any WalletCore.HostWalletConnection {
        try await hostCall { KMPHostWalletConnection(try await store.open(walletID: walletId)) }
    }
}

private final class KMPHostWalletConnection: WalletCore.HostWalletConnection, @unchecked Sendable {
    private let connection: any HostWalletConnection
    init(_ connection: any HostWalletConnection) { self.connection = connection }

    func __read(keys: [WalletCore.WalletRecordKey]) async throws -> [WalletCore.WalletRecord] {
        try await hostCall { try await connection.read(keys.map { $0.swiftKey }).map { $0.bridgeRecord } }
    }

    func __page(collection: String, afterId: String?, limit: Int32) async throws -> [WalletCore.WalletRecord] {
        try await hostCall { try await connection.page(collection: collection, afterID: afterId, limit: Int(limit)).map { $0.bridgeRecord } }
    }

    func __commit(conditions: [WalletCore.WalletRecordCondition], changes: [WalletCore.WalletRecordChange]) async throws -> KotlinBoolean {
        let expected = conditions.map { WalletRecordCondition(key: $0.key.swiftKey, version: $0.version) }
        let updates = changes.map { change in WalletRecordChange(key: change.key.swiftKey,
            value: change.value.map { WalletRecordValue(version: $0.version, payload: $0.payload) }) }
        return try await hostCall { KotlinBoolean(bool: try await connection.commit(conditions: expected, changes: updates)) }
    }

    func __reserveErasure() async throws { try await hostCall { try await connection.reserveErasure() } }
    func __erase() async throws { try await hostCall { try await connection.erase() } }
    func __close() async throws { try await hostCall { try await connection.close() } }
}

private func hostCall<T>(_ operation: () async throws -> T) async throws -> T {
    do {
        try Task.checkCancellation()
        return try await operation()
    } catch is CancellationError {
        try WalletBridgeHostStorageErrors.shared.cancel()
        throw CancellationError()
    } catch {
        let failure: WalletCore.HostWalletStorageFailure
        switch error as? HostWalletStorageError {
        case .locked: failure = .locked
        case .corrupt: failure = .corrupt
        case .inUse: failure = .inUse
        default: failure = .unavailable
        }
        try WalletBridgeHostStorageErrors.shared.raise(reason: failure)
        throw error
    }
}

private extension WalletCore.WalletRecordKey {
    var swiftKey: WalletRecordKey { WalletRecordKey(collection: collection, id: id) }
}

private extension WalletRecord {
    var bridgeRecord: WalletCore.WalletRecord {
        WalletCore.WalletRecord(key: WalletCore.WalletRecordKey(collection: key.collection, id: key.id),
                               value: WalletCore.WalletRecordValue(version: value.version, payload: value.payload))
    }
}
#endif
