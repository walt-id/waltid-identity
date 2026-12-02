import Foundation
import WalletSDK

private struct RefusingStore: HostWalletStore {
    let failure: HostWalletStorageError?
    func open(walletID: String) async throws -> any HostWalletConnection {
        if let failure { throw failure }
        throw CancellationError()
    }
}

/// Exercises an integrator's async connection using independent handles and a second wallet.
func checkHostStore(_ store: any HostWalletStore) async throws {
    let id = UUID().uuidString
    let a = try await store.open(walletID: id)
    let b = try await store.open(walletID: id)
    let other = try await store.open(walletID: UUID().uuidString)
    let key = WalletRecordKey(collection: "test", id: "one")
    let second = WalletRecordKey(collection: "test", id: "two")
    let absent = WalletRecordCondition(key: key, version: nil)
    let insert = WalletRecordChange(key: key, value: WalletRecordValue(version: "v1", payload: "original"))
    func require(_ result: Bool) throws {
        if !result { throw NSError(domain: "Host store conformance", code: 1) }
    }
    let opaqueIDs = ["\u{00e9}", "e\u{0301}"].map { WalletRecordKey(collection: "test", id: $0) }
    try require(Set(opaqueIDs).count == 2)
    try require(try await a.commit(conditions: [absent], changes: [insert]))
    try require(try await other.commit(conditions: [absent], changes: [insert]))
    let expect = [WalletRecordCondition(key: key, version: "v1")]
    let next = WalletRecordChange(key: key, value: WalletRecordValue(version: "v2", payload: "won"))
    async let l = a.commit(conditions: expect, changes: [next])
    async let r = b.commit(conditions: expect, changes: [next])
    let (first, secondWriter) = try await (l, r)
    try require(first != secondWriter)
    let extra = WalletRecordChange(key: second, value: WalletRecordValue(version: "v3", payload: "uncommitted"))
    try require(try await !b.commit(conditions: expect, changes: [extra, insert]))
    try require(try await a.read([second]).isEmpty)
    let cancelled = Task {
        withUnsafeCurrentTask { $0?.cancel() }
        return try await a.commit(conditions: [], changes: [extra])
    }
    do {
        _ = try await cancelled.value
        try require(false)
    } catch is CancellationError {}
    try require(try await a.read([second]).isEmpty)
    var excluded = false
    do { try await a.reserveErasure() } catch { excluded = true }
    try require(excluded)
    try await a.close()
    try await b.close()
    let fresh = try await store.open(walletID: id)
    try require(try await fresh.page(collection: "test", afterID: nil, limit: 1).first?.value.version == "v2")
    try require(try await fresh.page(collection: "test", afterID: "one", limit: 1).isEmpty)
    try await fresh.reserveErasure()
    try await fresh.erase()
    try await fresh.close()
    let empty = try await store.open(walletID: id)
    try require(try await empty.read([key]).isEmpty)
    try require(try await other.read([key]).first?.value.payload == "original")
    try await empty.close()
    try await other.reserveErasure()
    try await other.erase()
    try await other.close()
    for failure: HostWalletStorageError? in [.locked, .corrupt, .unavailable, .inUse, nil] {
        do {
            _ = try await Wallet(configuration: .init(walletID: UUID().uuidString,
                persistence: .hostManaged(RefusingStore(failure: failure)), registersDigitalCredentials: false))
            try require(false)
        } catch WalletError.hostStorage(let reason) {
            try require(reason == failure)
        } catch WalletError.storageInUse {
            try require(failure == .inUse)
        } catch WalletError.cancelled {
            try require(failure == nil)
        } catch is CancellationError {
            try require(failure == nil)
        }
    }
}
