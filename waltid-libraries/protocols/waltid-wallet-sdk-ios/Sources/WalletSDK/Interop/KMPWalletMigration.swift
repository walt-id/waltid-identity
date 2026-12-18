import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

extension KMPWalletCoreBridge: MigrationCore {
    var migrationCore: (any MigrationCore)? { self }

    private var documents: WalletBridgeMigration {
        get throws {
            guard let value = bridge.migration else { throw WalletError.internalFailure("Wallet migration is unavailable") }
            return value
        }
    }

    private func decoded<T: Decodable>(_ result: any WalletBridgeResult) throws -> T {
        let json: String = try Self.successValue(result, as: String.self, operation: "read migration result")
        return try JSONDecoder().decode(T.self, from: Data(json.utf8))
    }

    func migrationReview() async throws -> MigrationReviewData { try await decoded(documents.reviewExport()) }

    func write(token: String, ids: [String], includeHistory: Bool, passphrase: String, path: String) async throws {
        _ = try await Self.successAnyValue(documents.write(token: token, ids: ids, includeHistory: includeHistory, passphrase: passphrase, path: path),
                                           operation: "save encrypted wallet data")
    }

    func writeHistory(passphrase: String, path: String) async throws {
        _ = try await Self.successAnyValue(documents.writeHistory(passphrase: passphrase, path: path),
                                           operation: "save encrypted transaction log")
    }

    func preview(path: String, passphrase: String) async throws -> MigrationReviewData {
        try await decoded(documents.preview(path: path, passphrase: passphrase))
    }

    func discard(token: String) async throws {
        _ = try await Self.successAnyValue(documents.discard(token: token), operation: "discard migration review")
    }

    func apply(token: String, ids: [String], history: Bool) async throws -> MigrationReceipt {
        try await decoded(documents.apply(token: token, ids: ids, history: history))
    }

    func pending() async throws -> [MigrationReceipt] { try await decoded(documents.pending()) }
    func next(id: String) async throws -> MigrationStepData { try await decoded(documents.next(id: id)) }

    func postpone(restore: String, item: String) async throws {
        _ = try await Self.successAnyValue(documents.postpone(restoreId: restore, itemId: item), operation: "postpone issuer request")
    }

    func beginVisit(restore: String, item: String) async throws -> String {
        try await Self.successValue(documents.beginVisit(restoreId: restore, itemId: item), as: String.self, operation: "open issuer service")
    }

    func submitOffer(restore: String, item: String, request: IssuanceRequest) async throws -> String {
        return try await Self.successValue(documents.submitOffer(restoreId: restore, itemId: item, request: request.toKMP()),
                                           as: String.self, operation: "review issuer offer")
    }
}
#endif
