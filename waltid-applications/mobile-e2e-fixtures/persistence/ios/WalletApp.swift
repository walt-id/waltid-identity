import Foundation
import SwiftUI
import UIKit
import WalletSDKShared

@main
struct PersistenceConsumer: App {
    var body: some Scene { WindowGroup { ConsumerView() } }
}

@MainActor
private struct ConsumerView: View {
    @State private var result = "Ready"
    @State private var wallet: Wallet?
    @State private var busy = false

    var body: some View {
        VStack {
            Text(result).accessibilityIdentifier("result")
            ForEach(["Receive", "Count", "Present", "Erase", "Share"], id: \.self) { operation in
                Button(operation) { Task { await run(operation) } }.disabled(busy)
            }
        }.task {
            let args = ProcessInfo.processInfo.arguments
            if let index = args.firstIndex(of: "--wallet-operation"), args.indices.contains(index + 1) {
                await run(args[index + 1])
            }
        }
    }

    private var storage: WalletPersistence {
        #if HOST_STORAGE
        let directory = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("host-wallets", isDirectory: true)
        return .hostManaged(HostDiskStore(directory: directory))
        #else
        return WalletPersistence()
        #endif
    }

    private func fixture(_ path: String, key: String) async throws -> URL {
        guard let url = URL(string: "http://localhost:18760" + path) else { throw ConsumerError.fixture }
        let (bytes, response) = try await URLSession.shared.data(from: url)
        guard (response as? HTTPURLResponse)?.statusCode == 200,
              let value = try JSONDecoder().decode([String: String].self, from: bytes)[key],
              let endpoint = URL(string: value) else { throw ConsumerError.fixture }
        return endpoint
    }

    private func checkExtension() async throws {
        let shared = try await Wallet(configuration: SharedWallet.configuration())
        do {
            guard case .active = try await shared.signingIdentity.initialize() else { throw ConsumerError.identity }
            _ = try await shared.setCredentialStatusMaintenance(.enabled)
            let expected = try await SharedWallet.verification(shared)
            let receipt = try SharedWallet.receipt()
            if FileManager.default.fileExists(atPath: receipt.path) { try FileManager.default.removeItem(at: receipt) }
            guard let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first,
                  let parent = scene.windows.first(where: { $0.isKeyWindow })?.rootViewController else { throw ConsumerError.operation }
            let picker = UIActivityViewController(activityItems: ["Read the shared synthetic wallet"], applicationActivities: nil)
            picker.popoverPresentationController?.sourceView = parent.view
            let completed = await withCheckedContinuation { continuation in
                picker.completionWithItemsHandler = { _, completed, _, _ in continuation.resume(returning: completed) }
                parent.present(picker, animated: true)
            }
            guard completed && (try? Data(contentsOf: receipt)) == expected else { throw ConsumerError.extensionResult }
            try FileManager.default.removeItem(at: receipt)
            try await shared.deleteLocalData()
        } catch {
            try? await shared.close()
            throw error
        }
    }

    private func run(_ operation: String) async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        do {
            #if OPTIONAL_ADAPTERS
            try checkOptionalProducts()
            #endif
            let current: Wallet
            if let wallet { current = wallet }
            else {
                let profiles = operation.hasPrefix("Import") ? try await MigrationRestart.profiles() : []
                current = try await Wallet(configuration: .init(walletID: "persistence-qa", persistence: storage,
                    keyAuthorization: .init(policy: .none), issuance: .init(migrationProfiles: profiles), registersDigitalCredentials: false))
                wallet = current
            }
            switch operation {
            case "Share":
                try await checkExtension()
                result = "Sharing checked"
            case "ImportVisit", "ImportOffer", "ImportFinish", "ImportCheck":
                result = try await MigrationRestart.run(operation, wallet: current)
            #if HOST_STORAGE
            case "Conformance":
                let directory = FileManager.default.temporaryDirectory.appendingPathComponent("host-conformance", isDirectory: true)
                try await checkHostStore(HostDiskStore(directory: directory))
                result = "Conformance passed"
            #endif
            case "Receive":
                guard case .active = try await current.signingIdentity.initialize() else { throw ConsumerError.identity }
                let offer = try await fixture("/offer/pid", key: "credentialOffer")
                let session = try await current.startIssuance(.init(offer: offer))
                guard case let .preAuthorized(grant) = session.grant,
                      case let .stored(_, ids) = try await grant.accept(clientID: "persistence-test"), ids.count == 1
                else { throw ConsumerError.issuance }
                result = "Received \(try await current.credentials().count)"
            case "Count":
                result = "Stored \(try await current.credentials().count)"
            case "Present":
                let request = try await fixture("/presentation/bound", key: "request")
                guard case let .ready(preview) = try await current.previewPresentation(request: request),
                      preview.credentialOptions.count == 1, let option = preview.credentialOptions.first
                else { throw ConsumerError.review }
                let review = try await current.reviewPresentation(previewHandle: preview.previewHandle,
                    selection: .init(credentials: [option.selection]))
                guard case .transmitted(.succeeded) = try await current.submitPresentation(review) else { throw ConsumerError.presentation }
                result = "Presented"
            case "Erase":
                try await current.deleteLocalData()
                result = "Erased"
            default: throw ConsumerError.operation
            }
        } catch {
            result = "\(operation) failed (\(type(of: error)))"
        }
        // The driver reads this synthetic QA result after launching the real app. Never write wallet data here.
        let receipt = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("persistence-result")
        try? Data(result.utf8).write(to: receipt, options: .atomic)
    }
}

private enum ConsumerError: Error { case fixture, identity, issuance, review, presentation, operation, extensionResult }
