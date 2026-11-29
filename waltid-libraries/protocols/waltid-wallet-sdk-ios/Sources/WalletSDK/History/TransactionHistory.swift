import Foundation

public struct WalletHistoryClaim: Codable, Sendable, Equatable {
    public let credentialType: String
    public let path: [String]
}

public struct WalletHistoryParty: Codable, Sendable {
    public let legalName, identifier, memberState, certificateSha256: String
    public let contacts: [String]
}

public struct WalletHistoryFacts: Codable, Sendable {
    public let outcome: String
    public let reason, notification, operation, protection: String?
    public let relyingParty: WalletHistoryParty?
    public let requested, selected, unavoidable, disclosed, constructed: [WalletHistoryClaim]
    public let issuer: String?
    public let issuerMetadataSigned: Bool?
    public let trustedReaderNames: [String]?
    public let offered: [String]
    public let selectedCopies: [String: Int]
    public let copiesRequested, copiesSaved: Int?
    public let approvedPayment: [String: String]?
}

public struct WalletHistoryLinks: Codable, Sendable {
    public let credentialIds: [String]
    public let pendingId, relatedId: String?
    public let pendingIds: [String]
}

public struct WalletHistoryEntry: Codable, Sendable, Identifiable {
    public let id, type, result, provenance: String
    public let time: String?
    public let facts: WalletHistoryFacts?
    public let links: WalletHistoryLinks
}

public struct WalletHistoryPage: Decodable, Sendable {
    public let entries: [WalletHistoryEntry]
    public let nextCursor: String?
}

public struct WalletHistoryDetail: Decodable, Sendable {
    public struct Row: Codable, Sendable { public let label, value: String }
    public struct Content: Decodable, Sendable {
        public let title: String
        public let rows: [Row]
        public let reportable: Bool
    }
    public let entry: WalletHistoryEntry
    public let detail: Content
}

public struct WalletTransactionReceipt: Codable, Sendable {
    public struct Review: Codable, Sendable {
        public let rows: [WalletHistoryDetail.Row]
        public let signedJson: String
    }

    public let reportId: String?
    public let jws: String
    public let verificationKey: [String: String]
    public let review: Review?
}

protocol HistoryCore: Sendable {
    func readHistory(type: String?, cursor: String?, limit: Int32) async throws -> WalletHistoryPage
    func readEntry(id: String) async throws -> WalletHistoryDetail?
    func purgeEntry(id: String) async throws -> Bool
    func reportHandoff(id: String, cancelled: Bool) async throws
    func enrollReceiptKey() async throws -> [String: String]
    func prepareReceipt(id: String) async throws -> WalletTransactionReceipt
}

public extension Wallet {
    private var history: any HistoryCore {
        get throws {
            guard let core = bridge.historyCore else { throw WalletError.internalFailure("Wallet history is unavailable") }
            return core
        }
    }

    func historyPage(type: String? = nil, cursor: String? = nil, limit: Int = 50) async throws -> WalletHistoryPage {
        guard (1...100).contains(limit) else { throw WalletError.internalFailure("Invalid history page size") }
        return try await history.readHistory(type: type, cursor: cursor, limit: Int32(limit))
    }

    func historyEntry(id: String) async throws -> WalletHistoryDetail? { try await history.readEntry(id: id) }
    func purgeHistoryEntry(id: String) async throws -> Bool { try await history.purgeEntry(id: id) }
    func recordReportHandoff(reportID: String, cancelled: Bool) async throws { try await history.reportHandoff(id: reportID, cancelled: cancelled) }
    /// Opens the wallet’s protected receipt key and returns public material for enrollment.
    func enrollReceiptVerificationKey() async throws -> [String: String] { try await history.enrollReceiptKey() }
    func prepareHistoryReport(id: String) async throws -> WalletTransactionReceipt { try await history.prepareReceipt(id: id) }
}
