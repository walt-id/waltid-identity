import Foundation

/// Trusted configuration for portability of one end-user credential type.
public struct MigrationCredentialProfile: Codable, Sendable {
    /// The issuer's legal role in the portability descriptor.
    public enum IssuerType: String, Codable, Sendable {
        /// Issues person identification data.
        case PIDProvider
        /// Issues qualified electronic attestations of attributes.
        case QEAAProvider
        /// Issues non-qualified electronic attestations of attributes.
        case NonQEAAProvider
        /// Issues electronic attestations on behalf of a public-sector authentic source.
        case PubEEAProvider
    }
    private let authority: [String: String]
    /// The signed SD-JWT VC type or mdoc document type.
    public let credentialType: String
    /// The issuer display name established during onboarding.
    public let issuerName: String
    /// The scheme used for the issuer's legal identifier.
    public let identifierScheme: String
    /// The issuer's legal identifier in the configured scheme.
    public let identifier: String
    /// The issuing organization's role.
    public let issuerType: IssuerType
    /// The issuer service where the holder can obtain a fresh credential offer.
    public let supplyPointURL: URL
    /// Whether the holder may include the signed values of an eligible unbound credential.
    public let permitsValueTransfer: Bool

    /// Registers a credential type and its issuer using information provisioned by the host.
    ///
    /// - Parameters:
    ///   - authority: Receipt authority for verifying the credential's signature, issuer and format.
    ///   - credentialType: Signed SD-JWT VC type or mdoc document type.
    ///   - issuerName: Display name provided by the issuer during onboarding.
    ///   - identifierScheme: Scheme that defines the issuer's legal identifier.
    ///   - identifier: Issuer identifier within that scheme.
    ///   - issuerType: Legal role used in the exported descriptor.
    ///   - supplyPointURL: Issuer service the holder can visit to request a new credential.
    ///   - permitsValueTransfer: Permits the holder to include eligible unbound credential values during export. Defaults to false.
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

/// A credential entry that the wallet has classified for export or import review.
public struct MigrationItem: Decodable, Identifiable, Sendable {
    /// How this wallet can handle the reviewed credential.
    public enum Action: String, Decodable, Sendable {
        /// The wallet can transfer the signed credential value with the holder's consent.
        case restoreFromFile = "RestoreFromFile"
        /// The holder can obtain a newly issued credential from a registered issuer.
        case requestFromIssuer = "RequestFromIssuer"
        /// Available metadata or issuer trust is insufficient to transfer or reissue this credential.
        case unavailable = "Unavailable"
    }
    /// The identifier to use when selecting this review entry.
    public let id: String
    /// The credential type shown to the holder.
    public let credentialType: String
    /// The issuer shown in review when the wallet has issuer information.
    public let issuer: String?
    /// The operation the host can offer for this item.
    public let action: Action
}

struct MigrationReviewData: Decodable, Sendable {
    let token: String
    let items: [MigrationItem]
    let historyCount: Int
    let historyStartsAfterUpgrade: Bool?
}

/// A source-wallet inventory for choosing which eligible credential values to export.
public struct MigrationExportReview: Sendable {
    let data: MigrationReviewData
    /// The credentials to display before exporting.
    public var items: [MigrationItem] { data.items }
    /// The number of retained transactions the file will carry.
    public var historyCount: Int { data.historyCount }
    /// Indicates that the wallet began retaining history after an upgrade.
    public var historyStartsAfterUpgrade: Bool { data.historyStartsAfterUpgrade ?? false }
}

/// An authenticated file review bound to the destination wallet that opened it.
public struct MigrationImportReview: Sendable {
    let data: MigrationReviewData
    let core: any MigrationCore
    /// The credentials and available restore actions to show before consent.
    public var items: [MigrationItem] { data.items }
    /// The number of transactions available if the holder chooses to restore history.
    public var historyCount: Int { data.historyCount }
    /// Releases the reviewed document when the holder leaves without applying it.
    public func discard() async { try? await core.discard(token: data.token) }
}

/// The credential and history choices approved by the holder for one authenticated review.
public struct MigrationImportSelection: Sendable {
    /// The reviewed credential identifiers selected by the holder.
    public let itemIDs: Set<String>
    /// Whether the holder approved merging the file’s transaction history.
    public let restoreHistory: Bool
    /// Records the holder's choices for the destination wallet.
    ///
    /// - Parameters:
    ///   - itemIDs: Identifiers selected from the current import review.
    ///   - restoreHistory: Whether to merge the authenticated transaction log, independently of credential selection.
    public init(itemIDs: Set<String>, restoreHistory: Bool) {
        self.itemIDs = itemIDs
        self.restoreHistory = restoreHistory
    }
}

/// A reviewed credential and its outcome in the destination wallet.
public struct MigrationItemResult: Decodable, Sendable {
    /// The outcome recorded for one credential after consent.
    public enum Disposition: String, Decodable, Sendable {
        /// The signed credential from the file was stored locally.
        case restored = "Restored"
        /// The entry was omitted or its signed value was already present.
        case skipped = "Skipped"
        /// A conflicting local credential was preserved.
        case conflict = "Conflict"
        /// A selected issuer request still needs completion.
        case pending = "Pending"
        /// Normal issuance saved a fresh credential for this request.
        case reissued = "Reissued"
    }
    /// The reviewed credential associated with this outcome.
    public let item: MigrationItem
    /// The latest outcome for this item.
    public let disposition: Disposition
}

struct MigrationReceipt: Decodable, Sendable { let id: String; let items: [MigrationItemResult] }

/// A destination-wallet receipt for an applied selection and any outstanding issuer requests.
public struct MigrationRestore: Identifiable, Sendable {
    /// The durable restore identifier used to resume issuer work.
    public let id: String
    /// The per-credential outcomes at the time this receipt was read.
    public let items: [MigrationItemResult]
    let wallet: Wallet
    init(_ receipt: MigrationReceipt, wallet: Wallet) {
        id = receipt.id
        items = receipt.items
        self.wallet = wallet
    }
    /// Returns the next issuer step from durable wallet state, giving selected PIDs priority.
    public func nextReissuance() async throws -> MigrationReissuanceStep { try await wallet.nextMigrationReissuance(id) }
}

/// The next host action for the selected credentials that need an issuer.
public enum MigrationReissuanceStep: Sendable {
    /// Ask the holder to visit the registered issuer service for this item.
    case visitIssuer(MigrationItem, URL)
    /// Present the normal issuance review for the matched offer.
    case reviewOffer(IssuanceSession)
    /// Resume the stored deferred issuance identified by this continuation.
    case resumeDeferred(DeferredIssuanceID)
    /// The wallet has an existing issuance session for this item.
    case awaitingIssuance(IssuanceSessionID)
    /// Show the item whose issuer registration is unavailable.
    case unavailable(MigrationItem)
    /// All selected issuer work in this restore has completed.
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

    /// Reads the wallet's eligible credentials and retained history for the export screen.
    func reviewMigrationExport() async throws -> MigrationExportReview {
        try await MigrationExportReview(data: migration.migrationReview())
    }

    /// Writes an authenticated, passphrase-encrypted migration document at the chosen destination.
    ///
    /// - Parameters:
    ///   - review: Current export inventory obtained from this wallet.
    ///   - ids: Identifiers of eligible credentials whose signed values the holder agreed to include.
    ///   - passphrase: Holder-selected passphrase for encrypting the document.
    ///   - destination: Writable file URL chosen by the holder.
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

    /// Authenticates the complete document and returns the rows the host can offer for selection.
    ///
    /// - Parameters:
    ///   - source: Readable file URL obtained from the document picker.
    ///   - passphrase: Passphrase used to encrypt the document.
    func previewMigrationImport(from source: URL, passphrase: String) async throws -> MigrationImportReview {
        guard source.isFileURL else { throw WalletError.invalidInput("Choose a local document URL") }
        let core = try migration
        return try await MigrationImportReview(data: core.preview(path: source.path, passphrase: passphrase), core: core)
    }

    /// Applies the approved selection and records any issuer requests for later completion.
    ///
    /// - Parameters:
    ///   - review: Authenticated import review opened in this destination wallet.
    ///   - selection: Credential identifiers and independent history choice approved by the holder.
    func applyMigrationImport(_ review: MigrationImportReview, selection: MigrationImportSelection) async throws -> MigrationRestore {
        try await MigrationRestore(migration.apply(token: review.data.token, ids: Array(selection.itemIDs),
                                                   history: selection.restoreHistory), wallet: self)
    }

    /// Lists restores with outstanding issuer work in the open wallet.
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

    /// Records the selected issuer visit and returns the service URL to open for the holder.
    ///
    /// - Parameters:
    ///   - restoreID: Identifier of the applied restore in this wallet.
    ///   - itemID: Reviewed issuer request returned by the next reissuance step.
    func beginMigrationIssuerVisit(restoreID: String, itemID: String) async throws -> URL {
        let service = try await migration.beginVisit(restore: restoreID, item: itemID)
        guard let url = URL(string: service) else { throw WalletError.invalidInput("Issuer service is unavailable") }
        return url
    }

    /// Matches the offer returned by an issuer visit and opens its normal issuance session.
    ///
    /// - Parameters:
    ///   - restoreID: Identifier of the restore that started the issuer visit.
    ///   - itemID: Reviewed item selected for reissuance.
    ///   - request: Credential offer received from the issuer during that visit.
    func submitMigrationOffer(restoreID: String, itemID: String, request: IssuanceRequest) async throws -> IssuanceSession {
        let id = try await migration.submitOffer(restore: restoreID, item: itemID, request: request)
        guard let sessionID = IssuanceSessionID(rawValue: id), let session = try await resumeIssuance(sessionID) else { throw WalletError.internalFailure("Reopen pending issuer requests") }
        return session
    }
}
