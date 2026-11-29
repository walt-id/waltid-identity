import Foundation

/// Trusted configuration for portability of one end-user credential type.
public struct MigrationCredentialProfile: Codable, Sendable {
    public enum IssuerType: String, Codable, Sendable { case PIDProvider, QEAAProvider, NonQEAAProvider, PubEEAProvider }
    private let authority: [String: String]
    public let credentialType: String
    public let issuerName: String
    public let identifierScheme: String
    public let identifier: String
    public let issuerType: IssuerType
    public let supplyPointURL: URL
    public let permitsValueTransfer: Bool

    public init(authority: CredentialReceiptAuthority, credentialType: String, issuerName: String,
                identifierScheme: String, identifier: String, issuerType: IssuerType,
                supplyPointURL: URL, permitsValueTransfer: Bool = false) {
        self.authority = authority.fields
        self.credentialType = credentialType
        self.issuerName = issuerName
        self.identifierScheme = identifierScheme
        self.identifier = identifier
        self.issuerType = issuerType
        self.supplyPointURL = supplyPointURL
        self.permitsValueTransfer = permitsValueTransfer
    }
}

public struct MigrationItem: Decodable, Identifiable, Sendable {
    public enum Action: String, Decodable, Sendable {
        case restoreFromFile = "RestoreFromFile", requestFromIssuer = "RequestFromIssuer", unavailable = "Unavailable"
    }
    public let id: String
    public let credentialType: String
    public let issuer: String?
    public let action: Action
}

struct MigrationReviewData: Decodable, Sendable {
    let token: String
    let items: [MigrationItem]
    let historyCount: Int
    let historyStartsAfterUpgrade: Bool?
}

public struct MigrationExportReview: Sendable {
    let data: MigrationReviewData
    public var items: [MigrationItem] { data.items }
    public var historyCount: Int { data.historyCount }
    public var historyStartsAfterUpgrade: Bool { data.historyStartsAfterUpgrade ?? false }
}

public struct MigrationImportReview: Sendable {
    let data: MigrationReviewData
    let core: any MigrationCore
    public var items: [MigrationItem] { data.items }
    public var historyCount: Int { data.historyCount }
    public func discard() async { try? await core.discard(token: data.token) }
}

public struct MigrationImportSelection: Sendable {
    public let itemIDs: Set<String>
    public let restoreHistory: Bool
    public init(itemIDs: Set<String>, restoreHistory: Bool) {
        self.itemIDs = itemIDs
        self.restoreHistory = restoreHistory
    }
}

public struct MigrationItemResult: Decodable, Sendable {
    public enum Disposition: String, Decodable, Sendable {
        case restored = "Restored", skipped = "Skipped", conflict = "Conflict", pending = "Pending", reissued = "Reissued"
    }
    public let item: MigrationItem
    public let disposition: Disposition
}

struct MigrationReceipt: Decodable, Sendable { let id: String; let items: [MigrationItemResult] }

public struct MigrationRestore: Identifiable, Sendable {
    public let id: String
    public let items: [MigrationItemResult]
    let wallet: Wallet
    init(_ receipt: MigrationReceipt, wallet: Wallet) {
        id = receipt.id
        items = receipt.items
        self.wallet = wallet
    }
    public func nextReissuance() async throws -> MigrationReissuanceStep { try await wallet.nextMigrationReissuance(id) }
}

public enum MigrationReissuanceStep: Sendable {
    case visitIssuer(MigrationItem, URL)
    case reviewOffer(IssuanceSession)
    case resumeDeferred(DeferredIssuanceID)
    case awaitingIssuance(IssuanceSessionID)
    case unavailable(MigrationItem)
    case complete
}

struct MigrationStepData: Decodable, Sendable {
    let kind: String
    let continuation: String?
    let item: MigrationItem?
    let url: URL?
    let session: String?
}

protocol MigrationCore: Sendable {
    func writeHistory(passphrase: String, path: String) async throws
    func migrationReview() async throws -> MigrationReviewData
    func write(token: String, ids: [String], passphrase: String, path: String) async throws
    func preview(path: String, passphrase: String) async throws -> MigrationReviewData
    func discard(token: String) async throws
    func apply(token: String, ids: [String], history: Bool) async throws -> MigrationReceipt
    func pending() async throws -> [MigrationReceipt]
    func next(id: String) async throws -> MigrationStepData
    func beginVisit(restore: String, item: String) async throws -> String
    func submitOffer(restore: String, item: String, request: IssuanceRequest) async throws -> String
}

public extension Wallet {
    private var migration: any MigrationCore {
        get throws {
            guard let core = bridge.migrationCore else { throw WalletError.internalFailure("Wallet migration is unavailable") }
            return core
        }
    }

    func reviewMigrationExport() async throws -> MigrationExportReview {
        try await MigrationExportReview(data: migration.migrationReview())
    }

    /// Writes a complete encrypted file and then publishes it to the chosen destination.
    func exportMigration(_ review: MigrationExportReview, includingValuesFor ids: Set<String>,
                         passphrase: String, to destination: URL) async throws {
        try await publishEncryptedFile(to: destination) { path in
            try await migration.write(token: review.data.token, ids: Array(ids), passphrase: passphrase, path: path)
        }
    }

    /// Exports the encrypted TS10 transaction log to the holder's chosen local file.
    func exportTransactionLog(passphrase: String, to destination: URL) async throws {
        try await publishEncryptedFile(to: destination) { path in
            try await migration.writeHistory(passphrase: passphrase, path: path)
        }
    }

    private func publishEncryptedFile(to destination: URL, write: (String) async throws -> Void) async throws {
        guard destination.isFileURL else { throw WalletError.invalidInput("Choose a local document URL") }
        let manager = FileManager.default
        let staging = destination.deletingLastPathComponent().appendingPathComponent(UUID().uuidString + ".tmp")
        defer { try? manager.removeItem(at: staging) }
        try await write(staging.path)
        try Task.checkCancellation()
        if manager.fileExists(atPath: destination.path) { _ = try manager.replaceItemAt(destination, withItemAt: staging) }
        else { try manager.moveItem(at: staging, to: destination) }
    }

    func previewMigrationImport(from source: URL, passphrase: String) async throws -> MigrationImportReview {
        guard source.isFileURL else { throw WalletError.invalidInput("Choose a local document URL") }
        let core = try migration
        return try await MigrationImportReview(data: core.preview(path: source.path, passphrase: passphrase), core: core)
    }

    func applyMigrationImport(_ review: MigrationImportReview, selection: MigrationImportSelection) async throws -> MigrationRestore {
        try await MigrationRestore(migration.apply(token: review.data.token, ids: Array(selection.itemIDs),
                                                   history: selection.restoreHistory), wallet: self)
    }

    func pendingMigrationRestores() async throws -> [MigrationRestore] {
        try await migration.pending().map { MigrationRestore($0, wallet: self) }
    }

    internal func nextMigrationReissuance(_ id: String) async throws -> MigrationReissuanceStep {
        let step = try await migration.next(id: id)
        switch step.kind {
        case "complete": return .complete
        case "visit": if let item = step.item, let url = step.url { return .visitIssuer(item, url) }
        case "unavailable": if let item = step.item { return .unavailable(item) }
        case "deferred": if let id = step.continuation.flatMap(DeferredIssuanceID.init(rawValue:)) { return .resumeDeferred(id) }
        case "awaiting": if let id = step.session.flatMap(IssuanceSessionID.init(rawValue:)) { return .awaitingIssuance(id) }
        case "review": if let id = step.session.flatMap(IssuanceSessionID.init(rawValue:)), let session = try await resumeIssuance(id) { return .reviewOffer(session) }
        default: break
        }
        throw WalletError.internalFailure("Reopen pending issuer requests")
    }

    /// Retains the destination item before a browser visit so its returned offer can resume normal issuance.
    func beginMigrationIssuerVisit(restoreID: String, itemID: String) async throws -> URL {
        let service = try await migration.beginVisit(restore: restoreID, item: itemID)
        guard let url = URL(string: service) else { throw WalletError.invalidInput("Issuer service is unavailable") }
        return url
    }

    func submitMigrationOffer(restoreID: String, itemID: String, request: IssuanceRequest) async throws -> IssuanceSession {
        let id = try await migration.submitOffer(restore: restoreID, item: itemID, request: request)
        guard let sessionID = IssuanceSessionID(rawValue: id), let session = try await resumeIssuance(sessionID) else { throw WalletError.internalFailure("Reopen pending issuer requests") }
        return session
    }
}
