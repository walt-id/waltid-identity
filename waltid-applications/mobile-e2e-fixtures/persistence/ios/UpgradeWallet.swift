import CryptoKit
import Foundation
import SwiftUI
import WalletSDK

/// One unchanged consumer compiled against both SDKs and installed over the same app container.
@main
struct UpgradeWallet: App {
    var body: some Scene {
        WindowGroup { Text("Wallet upgrade fixture").task { await run() } }
    }

    private struct Witness: Codable {
        let did: String
        let credential: String
        let session: String
        let grantHash: String
    }
    private enum Failure: Error { case fixture, identity, issuance, state, status, proof, erase }

    private func fixture(_ path: String, _ key: String) async throws -> URL {
        let (data, response) = try await URLSession.shared.data(from: URL(string: "http://localhost:18760/" + path)!)
        guard (response as? HTTPURLResponse)?.statusCode == 200,
              let text = try JSONDecoder().decode([String: String].self, from: data)[key], let url = URL(string: text)
        else { throw Failure.fixture }
        return url
    }

    private func run() async {
        let args = ProcessInfo.processInfo.arguments
        guard let index = args.firstIndex(of: "--upgrade"), args.indices.contains(index + 2) else { return }
        let phase = args[index + 1]
        let config = WalletConfiguration(walletID: args[index + 2], keyAuthorization: .init(policy: .none), registersDigitalCredentials: false)
        let cache = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        let witness = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("upgrade-witness")
        let result = cache.appendingPathComponent("upgrade-result")
        do {
            let wallet = try await Wallet(configuration: config)
            if phase == "seed" {
                guard case let .active(identity) = try await wallet.signingIdentity.initialize() else { throw Failure.identity }
                let offer = try await wallet.startIssuance(.init(offer: fixture("offer/pid", "credentialOffer")))
                guard case let .preAuthorized(grant) = offer.grant,
                      case let .stored(_, ids) = try await grant.accept(clientID: "persistence-upgrade"), ids.count == 1
                else { throw Failure.issuance }
                let pending = try await wallet.startIssuance(.init(offer: fixture("offer/pid", "credentialOffer")))
                guard let binding = try await wallet.setCredentialStatusMaintenance(.enabled)?.binding else { throw Failure.status }
                let value = Witness(did: identity.did, credential: ids[0], session: pending.id.rawValue,
                    grantHash: Data(SHA256.hash(data: Data(binding.utf8))).base64EncodedString())
                try JSONEncoder().encode(value).write(to: witness, options: [.atomic, .completeFileProtection])
                try await wallet.close()
            } else {
                let saved = try JSONDecoder().decode(Witness.self, from: Data(contentsOf: witness))
                guard case let .active(identity) = try await wallet.signingIdentity.state(), identity.did == saved.did,
                      try await wallet.credentials().map(\.id) == [saved.credential],
                      let session = IssuanceSessionID(rawValue: saved.session),
                      try await wallet.resumeIssuance(session)?.id == session else { throw Failure.state }
                guard let binding = try await wallet.credentialStatusMaintenanceEnrollment()?.binding,
                      Data(SHA256.hash(data: Data(binding.utf8))).base64EncodedString() == saved.grantHash
                else { throw Failure.status }
                let request = try await fixture("presentation/bound", "request")
                guard case let .ready(preview) = try await wallet.previewPresentation(request: request),
                      let option = preview.credentialOptions.first else { throw Failure.proof }
                let review = try await wallet.reviewPresentation(previewHandle: preview.previewHandle,
                                                                 selection: .init(credentials: [option.selection]))
                guard case .transmitted(.succeeded) = try await wallet.submitPresentation(review) else { throw Failure.proof }
                try await wallet.deleteLocalData()
                let fresh = try await Wallet(configuration: config)
                guard try await fresh.credentials().isEmpty, try await fresh.resumeIssuance(session) == nil else { throw Failure.erase }
                try await fresh.deleteLocalData()
                try FileManager.default.removeItem(at: witness)
            }
            try Data(phase.utf8).write(to: result, options: .atomic)
        } catch {
            // Return only the fixture stage or error type; the witness never leaves the app container.
            let detail = (error as? Failure).map { String(describing: $0) } ?? String(describing: type(of: error))
            try? Data(("failed " + detail).utf8).write(to: result, options: .atomic)
        }
    }
}
