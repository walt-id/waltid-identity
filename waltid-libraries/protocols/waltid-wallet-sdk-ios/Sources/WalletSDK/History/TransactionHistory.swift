import Foundation

/// A field reference without its value.
public struct WalletHistoryClaim: Decodable, Sendable, Equatable {
    /// Credential type or document type that gives the path its context.
    public let credentialType: String
    /// Field names in order from the root of the credential.
    public let path: [String]
}

/// The requester identified by the validated access certificate at the time of the request.
public struct WalletHistoryParty: Decodable, Sendable {
    /// Legal name from the certificate.
    public let legalName: String
    /// Organization identifier bound to the requester.
    public let identifier: String
    /// Country code of the registered organization.
    public let memberState: String
    /// SHA-256 fingerprint of the access certificate.
    public let certificateSHA256: String
    /// Contact details recorded from the certificate, if present.
    public let contacts: [String]
    private enum CodingKeys: String, CodingKey {
        case legalName, identifier, memberState, contacts
        case certificateSHA256 = "certificateSha256"
    }
}

/// A decision recorded by the wallet.
public struct WalletHistoryFacts: Decodable, Sendable, CustomStringConvertible {
    /// The last observed result of an operation.
    public enum Outcome: String, Decodable, Sendable {
        /// The wallet awaits a decision or a response.
        case pending = "Pending"
        /// The operation finished successfully.
        case completed = "Completed"
        /// The holder declined the request.
        case declined = "Declined"
        /// The operation failed.
        case failed = "Failed"
        /// The wallet could not confirm delivery.
        case deliveryUnconfirmed = "DeliveryUnconfirmed"
        /// The wallet prepared a signed report for review.
        case prepared = "Prepared"
        /// The host started sharing the report.
        case handoffStarted = "HandoffStarted"
        /// The holder cancelled the report.
        case cancelled = "Cancelled"
    }

    /// Last stage the wallet could establish.
    public let outcome: Outcome
    /// Recorded failure or interruption code, if known.
    public let reason: String?
    /// How far the refusal or error notification progressed.
    public let notification: String?
    /// Key or maintenance operation performed.
    public let operation: String?
    /// Key protection in effect at the time of the operation.
    public let protection: String?
    /// Authenticated requester, when the wallet could verify one.
    public let relyingParty: WalletHistoryParty?
    /// Fields the requester asked for.
    public let requested: [WalletHistoryClaim]
    /// Fields selected during review.
    public let selected: [WalletHistoryClaim]
    /// Fields included whenever the credential is shared.
    public let unavoidable: [WalletHistoryClaim]
    /// Fields in the confirmed disclosure.
    public let disclosed: [WalletHistoryClaim]
    /// Fields in a prepared response whose delivery may still be unknown.
    public let constructed: [WalletHistoryClaim]
    /// Issuer identifier recorded during issuance.
    public let issuer: String?
    /// Whether the issuer metadata was signed, when recorded.
    public let issuerMetadataSigned: Bool?
    /// Names of readers that passed the wallet’s trust checks.
    public let trustedReaderNames: [String]
    /// Credential configuration identifiers from the offer.
    public let offered: [String]
    /// Number of copies chosen for each configuration.
    public let selectedCopies: [String: Int]
    /// Total number of requested copies.
    public let copiesRequested: Int?
    /// Copies the wallet saved.
    public let copiesSaved: Int?
    /// Local payment consent terms. Settlement is outside the wallet’s knowledge.
    public let approvedPayment: [String: String]
    /// Omits private data from diagnostic output.
    public var description: String { "WalletHistoryFacts(<redacted>)" }
}

/// Local references for opening related items that still exist in this wallet.
public struct WalletHistoryLinks: Decodable, Sendable {
    /// Identifiers of saved copies in their original order.
    public let credentialIDs: [String]
    /// Another history entry, such as the request behind a report.
    public let relatedID: String?
    /// Identifiers of deferred issuance or delivery work.
    public let pendingIDs: [String]
    /// Issuance configuration for each copy or pending item.
    public let configurationByID: [String: String]
    /// Pending identifiers for copies that still need to be saved.
    public let awaitingSave: Set<String>
    private enum CodingKeys: String, CodingKey {
        case credentialIDs = "credentialIds"
        case relatedID = "relatedId"
        case pendingIDs = "pendingIds"
        case configurationByID = "configurationById"
        case awaitingSave
    }
}

/// A single event in the open wallet’s transaction history.
public struct WalletHistoryEntry: Decodable, Sendable, Identifiable, CustomStringConvertible {
    /// A default title and subtitle for the transaction list.
    public struct Summary: Decodable, Sendable {
        /// Recorded party or a description of the operation.
        public let name: String
        /// Short account of the decision or result.
        public let action: String
    }

    /// Stable identifier used to reopen or erase this entry.
    public let id: String
    /// Transaction type accepted by the history filter.
    public let type: String
    /// Original time as recorded. An imported time can lack a UTC offset.
    public let time: String?
    /// Transaction result in the portable record.
    public let result: String
    /// Origin of the evidence, such as this wallet or an import.
    public let provenance: String
    /// Suggested text for the list.
    public let summary: Summary
    /// Decision evidence, if supplied by the originating wallet.
    public let facts: WalletHistoryFacts?
    /// Local navigation targets. Resolve them again before opening them.
    public let links: WalletHistoryLinks
    /// Omits private data from diagnostic output.
    public var description: String { "WalletHistoryEntry(<redacted>)" }
}

/// A page of matching transactions in newest-first order.
public struct WalletHistoryPage: Decodable, Sendable {
    /// Matching entries in the selected wallet.
    public let entries: [WalletHistoryEntry]
    /// Continuation for this wallet and filter, or nil after the last page.
    public let nextCursor: String?
    /// Transaction type identifiers and suggested labels for a filter menu.
    public let filters: [String: String]
}

/// A stored transaction and its read-only review.
public struct WalletHistoryDetail: Decodable, Sendable, CustomStringConvertible {
    /// A labeled value for a read-only review.
    public struct Row: Decodable, Sendable {
        /// Field name or category.
        public let label: String
        /// Display text for the recorded value or its availability.
        public let value: String
    }

    /// The counterparty and the evidence available at the time.
    public struct Identity: Decodable, Sendable {
        /// Role in the transaction, such as issuer or requester.
        public let role: String
        /// Display name or an explanation when the identity is unknown.
        public let name: String
        /// What the wallet verified about the party.
        public let assurance: String
        /// Additional certificate or issuer details.
        public let rows: [Row]
    }

    /// A group of related transaction fields.
    public struct Group: Decodable, Sendable {
        /// Heading for this part of the review.
        public let title: String
        /// Fields in review order.
        public let rows: [Row]
    }

    /// A read-only review of the stored evidence or signed excerpt.
    public struct Content: Decodable, Sendable {
        /// Heading for the review.
        public let title: String
        /// Human-readable account of the result.
        public let outcome: String
        /// Where the wallet obtained this evidence.
        public let source: String
        /// Original transaction time, when available.
        public let time: String?
        /// Party details for issuance or sharing.
        public let identity: Identity?
        /// Groups of fields in review order.
        public let sections: [Group]
        /// Whether the recorded request can be signed for a report.
        public let reportable: Bool
    }

    /// Machine-readable record of the transaction.
    public let entry: WalletHistoryEntry
    /// Suggested presentation of the evidence in the record.
    public let detail: Content
    /// Omits private data from diagnostic output.
    public var description: String { "WalletHistoryDetail(<redacted>)" }
}

/// A signed excerpt for the holder to review before sharing.
public struct WalletTransactionReceipt: Decodable, Sendable, CustomStringConvertible {
    /// The content of the exact payload the wallet signed.
    public struct Review: Decodable, Sendable {
        /// Read-only review built from the signed excerpt.
        public let detail: WalletHistoryDetail.Content
        /// UTF-8 payload of the compact JWS.
        public let signedJSON: String
        private enum CodingKeys: String, CodingKey { case detail, signedJSON = "signedJson" }
    }

    /// Local identifier used when recording the share action.
    public let reportID: String
    /// Compact JWS to hand to the chosen recipient.
    public let jws: String
    /// Public JWK for key matching. A verifier must establish trust independently.
    public let verificationKey: [String: String]
    /// The signed fields the holder can inspect before sharing.
    public let review: Review
    /// Omits private data from diagnostic output.
    public var description: String { "WalletTransactionReceipt(<redacted>)" }

    private enum CodingKeys: String, CodingKey { case reportID = "reportId", jws, verificationKey, review }
}

/// A share action that the host can observe.
public enum ReportHandoff: Sendable {
    /// The host started sharing with the system.
    case started
    /// The holder declined to proceed or cancelled the system share sheet.
    case cancelled
}

protocol HistoryCore: Sendable {
    func readHistory(type: String?, cursor: String?, limit: Int32) async throws -> WalletHistoryPage
    func readEntry(id: String) async throws -> WalletHistoryDetail?
    func purgeEntry(id: String) async throws -> Bool
    func purgeAllHistory() async throws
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

    /// Reads one page of this wallet’s retained transactions.
    /// - Parameters:
    ///   - type: A transaction type from the page’s filters, or nil for all entries.
    ///   - cursor: The preceding page’s continuation for this wallet and type.
    ///   - limit: Number of entries to return, from 1 to 100.
    func historyPage(type: String? = nil, cursor: String? = nil, limit: Int = 50) async throws -> WalletHistoryPage {
        guard (1...100).contains(limit) else { throw WalletError.internalFailure("Invalid history page size") }
        return try await history.readHistory(type: type, cursor: cursor, limit: Int32(limit))
    }

    /// Reads a stored decision offline. Returns nil if the entry is gone.
    /// - Parameter id: The transaction identifier from a history page.
    func historyEntry(id: String) async throws -> WalletHistoryDetail? { try await history.readEntry(id: id) }

    /// Clears all history, including security incidents. Finish active sharing requests first.
    func purgeTransactionHistory() async throws { try await history.purgeAllHistory() }

    /// Erases one entry and prevents reimport into this wallet. Returns false if the entry was absent.
    /// - Parameter id: Identifier of the entry the holder chose to erase.
    func purgeHistoryEntry(id: String) async throws -> Bool { try await history.purgeEntry(id: id) }

    /// Records a share action. Only the recipient can confirm delivery.
    /// - Parameters:
    ///   - reportID: Local identifier from the prepared receipt.
    ///   - handoff: The action the app observed.
    func recordReportHandoff(reportID: String, handoff: ReportHandoff) async throws {
        try await history.reportHandoff(id: reportID, cancelled: handoff == .cancelled)
    }

    /// Opens the wallet’s protected receipt key and returns its public JWK for independent enrollment.
    func enrollReceiptVerificationKey() async throws -> [String: String] { try await history.enrollReceiptKey() }

    /// Signs an excerpt of a request and records its preparation. The host shows the review before sharing.
    /// - Parameter id: Identifier of a reportable transaction.
    func prepareHistoryReport(id: String) async throws -> WalletTransactionReceipt { try await history.prepareReceipt(id: id) }
}
