import CryptoKit
import Foundation
import WalletSDKShared

/// Each operation runs in a new app process against the Android producer's synthetic encrypted file.
enum MigrationRestart {
    enum Failure: Error { case fixture, selection, state, issuance }
    static func get(_ path: String) async throws -> Data {
        guard let url = URL(string: "http://localhost:18760/" + path) else { throw Failure.fixture }
        let (data, response) = try await URLSession.shared.data(from: url)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw Failure.fixture }
        return data
    }

    static func profiles() async throws -> [MigrationCredentialProfile] {
        try JSONDecoder().decode([MigrationCredentialProfile].self, from: await get("profiles"))
    }

    static func run(_ operation: String, wallet: Wallet) async throws -> String {
        let checkpoint = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("synthetic-session-digest")
        switch operation {
        case "ImportVisit":
            guard case .active = try await wallet.signingIdentity.initialize() else { throw Failure.state }
            let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: file) }
            try await get("interop/kotlin").write(to: file, options: [.atomic, .completeFileProtection])
            let metadata = try JSONDecoder().decode([String: String].self, from: await get("interop"))
            guard let password = metadata["passphrase"] else { throw Failure.fixture }
            let review = try await wallet.previewMigrationImport(from: file, passphrase: password)
            guard review.historyCount == 1, let value = review.items.first(where: { $0.action == .restoreFromFile }),
                  let pid = review.items.first(where: { $0.credentialType == "urn:eudi:pid:wal1874:test" }) else { throw Failure.selection }
            let restore = try await wallet.applyMigrationImport(review, selection: .init(itemIDs: [value.id, pid.id], restoreHistory: true))
            guard case let .visitIssuer(item, _) = try await restore.nextReissuance(), item.id == pid.id else { throw Failure.state }
            _ = try await wallet.beginMigrationIssuerVisit(restoreID: restore.id, itemID: item.id)
            return "Import awaiting issuer"
        case "ImportOffer":
            let info = try JSONDecoder().decode([String: String].self, from: await get("offer/pid"))
            guard let value = info["credentialOffer"], let offer = URL(string: value) else { throw Failure.fixture }
            let session = try await wallet.startIssuance(.init(offer: offer))
            try Data(SHA256.hash(data: Data(session.id.rawValue.utf8))).write(to: checkpoint, options: .atomic)
            return "Import offer linked"
        case "ImportFinish":
            guard let restore = try await wallet.pendingMigrationRestores().first,
                  case let .reviewOffer(session) = try await restore.nextReissuance(),
                  try Data(contentsOf: checkpoint) == Data(SHA256.hash(data: Data(session.id.rawValue.utf8))),
                  case let .preAuthorized(grant) = session.grant,
                  case let .stored(_, ids) = try await grant.accept(clientID: "persistence-test"), ids.count == 1,
                  case .complete = try await restore.nextReissuance() else { throw Failure.issuance }
            try FileManager.default.removeItem(at: checkpoint)
            return "Import completed once"
        case "ImportCheck":
            guard try await wallet.pendingMigrationRestores().isEmpty, try await wallet.credentialsPage(limit: 3).count == 2,
                  try await wallet.transactionHistoryPage(limit: 2).count == 1 else { throw Failure.state }
            return "Two credentials and selected history"
        default: throw Failure.state
        }
    }
}
