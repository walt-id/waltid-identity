import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

extension KMPWalletCoreBridge: HistoryCore {
    var historyCore: (any HistoryCore)? { self }

    private var walletHistory: WalletBridgeHistory {
        get throws {
            guard let history = bridge.history else { throw WalletError.internalFailure("Wallet history is unavailable") }
            return history
        }
    }

    var historyFilters: [(type: String, label: String)] {
        get throws { try walletHistory.filters.map { ($0.type, $0.label) } }
    }

    func availableHistoryCredentialIDs(entryID: String) async throws -> Set<String> {
        try await historyValue(walletHistory.availableCopies(entryId: entryID))
    }

    func historyCredential(entryID: String, credentialID: String) async throws -> Credential? {
        try await Self.decodeCredential(walletHistory.credential(entryId: entryID, credentialId: credentialID))
    }

    private func historyValue<T: Decodable>(_ result: any WalletBridgeResult) throws -> T {
        let text = try Self.successValue(result, as: String.self, operation: "access wallet history")
        do { return try JSONDecoder().decode(T.self, from: Data(text.utf8)) }
        catch { throw WalletError.internalFailure("Unable to decode wallet history") }
    }

    func readHistory(type: String?, cursor: String?, limit: Int32) async throws -> WalletHistoryPage {
        try await historyValue(walletHistory.page(type: type, cursor: cursor, limit: limit))
    }
    func readEntry(id: String) async throws -> WalletHistoryDetail? { try await historyValue(walletHistory.entry(id: id)) }
    func purgeEntry(id: String) async throws -> Bool { try await historyValue(walletHistory.purge(id: id)) }
    func purgeAllHistory() async throws {
        _ = try await Self.successAnyValue(walletHistory.purgeAll(), operation: "clear wallet history")
    }
    func reportHandoff(id: String, cancelled: Bool) async throws {
        _ = try await Self.successAnyValue(walletHistory.handoff(id: id, cancelled: cancelled), operation: "record report handoff")
    }
    func enrollReceiptKey() async throws -> [String: String] { try await historyValue(walletHistory.enrollKey()) }
    func prepareReceipt(id: String) async throws -> WalletTransactionReceipt { try await historyValue(walletHistory.receipt(id: id)) }
}
#endif
