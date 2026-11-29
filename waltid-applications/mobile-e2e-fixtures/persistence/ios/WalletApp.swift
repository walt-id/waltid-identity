import Foundation
import CryptoKit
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

    private func fixtureResponse<T: Decodable>(_ path: String, as type: T.Type) async throws -> T {
        guard let url = URL(string: "http://localhost:18760" + path) else { throw ConsumerError.fixture }
        let (bytes, response) = try await URLSession.shared.data(from: url)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw ConsumerError.fixture }
        return try JSONDecoder().decode(type, from: bytes)
    }

    private func fixture(_ path: String, key: String) async throws -> URL {
        guard let value = try await fixtureResponse(path, as: [String: String].self)[key],
              let endpoint = URL(string: value) else { throw ConsumerError.fixture }
        return endpoint
    }

    private var historyCA: String? {
        let args = ProcessInfo.processInfo.arguments
        guard let index = args.firstIndex(of: "--wallet-test-ca-pem"), args.indices.contains(index + 1) else { return nil }
        return args[index + 1]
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
                    keyAuthorization: .init(policy: .none), issuance: .init(migrationProfiles: profiles),
                    presentation: .init(verifierTrust: .init(x509TrustAnchorsPEM: historyCA.map { [$0] } ?? [])),
                    registersDigitalCredentials: false))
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
                let description = try await fixtureResponse(historyCA == nil ? "/presentation/bound" : "/history/presentation",
                    as: [String: String].self)
                guard let request = description["request"].flatMap(URL.init(string:)),
                      case let .ready(preview) = try await current.previewPresentation(request: request),
                      preview.credentialOptions.count == 1, let option = preview.credentialOptions.first
                else { throw ConsumerError.review }
                let review = try await current.reviewPresentation(previewHandle: preview.previewHandle,
                    selection: .init(credentials: [option.selection], disclosures: historyCA == nil ? nil : []))
                guard case .transmitted(.succeeded) = try await current.submitPresentation(review) else { throw ConsumerError.presentation }
                if historyCA != nil {
                    guard let state = description["state"] else { throw ConsumerError.fixture }
                    let received = try await fixtureResponse("/history/result/" + state, as: VerifierResult.self)
                    let entry = try await current.historyPage(type: "Presentation", limit: 1).entries.first
                    guard let paths = entry?.facts?.disclosed, Set(paths.map(\.path)) == Set(received.fields.map { [$0] })
                    else { throw ConsumerError.history }
                }
                result = "Presented"
            case "HistoryReview", "HistorySign", "HistoryPurge", "HistoryPurged":
                result = try await checkHistory(operation, wallet: current)
            case "HistoryRejected":
                let request = try await fixture("/history/mismatched-client", key: "request")
                var rejected = false
                do { _ = try await current.previewPresentation(request: request) } catch { rejected = true }
                let page = try await current.historyPage(type: "Presentation", limit: 1)
                guard rejected, let facts = page.entries.first?.facts, facts.relyingParty == nil, facts.disclosed.isEmpty
                else { throw ConsumerError.history }
                result = "Unauthenticated requester recorded"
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

/// Exercise only the public Swift API. Each operation runs in a fresh app process.
private func checkHistory(_ operation: String, wallet: Wallet) async throws -> String {
    let presentations = try await wallet.historyPage(type: "Presentation", limit: 1)
    if operation == "HistoryPurged" {
        let reports = try await wallet.historyPage(type: "DPAReport")
        guard presentations.entries.isEmpty, presentations.nextCursor == nil,
              reports.entries.first?.facts?.outcome == "Cancelled",
              try await wallet.credentials().count == 1 else { throw ConsumerError.history }
        return "Erasure survived restart"
    }
    guard let entry = presentations.entries.first, presentations.nextCursor == nil,
          let detail = try await wallet.historyEntry(id: entry.id), detail.detail.reportable,
          let facts = entry.facts, facts.outcome == "Completed" else { throw ConsumerError.history }
    switch operation {
    case "HistoryReview":
        let requested = Set(facts.requested.map(\.path))
        let disclosed = Set(facts.disclosed.map(\.path))
        guard requested == [["given_name"], ["family_name"], ["age_over_18"], ["birth_date"]],
              disclosed == [["given_name"], ["family_name"], ["age_over_18"]],
              facts.relyingParty?.legalName == "Synthetic History Verifier",
              facts.relyingParty?.identifier == "NTRAT-QA-1166", facts.relyingParty?.memberState == "AT"
        else { throw ConsumerError.history }
        return "Disclosure checked"
    case "HistorySign":
        let enrolled = try await wallet.enrollReceiptVerificationKey()
        let receipt = try await wallet.prepareHistoryReport(id: entry.id)
        guard let report = receipt.reportId else { throw ConsumerError.history }
        try verifyReceipt(receipt.jws, enrolled: enrolled, entry: entry.id)
        try await wallet.recordReportHandoff(reportID: report, cancelled: false)
        try await wallet.recordReportHandoff(reportID: report, cancelled: true)
        return "Receipt verified"
    case "HistoryPurge":
        guard try await wallet.purgeHistoryEntry(id: entry.id), try await wallet.historyEntry(id: entry.id) == nil
        else { throw ConsumerError.history }
        return "Presentation purged"
    default: throw ConsumerError.operation
    }
}

private func verifyReceipt(_ compact: String, enrolled: [String: String], entry: String) throws {
    func decode(_ text: String?) throws -> Data {
        guard var encoded = text?.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        else { throw ConsumerError.history }
        encoded += String(repeating: "=", count: (4 - encoded.count % 4) % 4)
        guard let bytes = Data(base64Encoded: encoded) else { throw ConsumerError.history }
        return bytes
    }
    let parts = compact.split(separator: ".").map(String.init)
    guard parts.count == 3, enrolled["kty"] == "EC", enrolled["crv"] == "P-256",
          let header = try JSONSerialization.jsonObject(with: decode(parts[0])) as? [String: Any],
          header["alg"] as? String == "ES256", header["typ"] as? String == "wallet-transaction-receipt+jwt",
          let payload = try JSONSerialization.jsonObject(with: decode(parts[1])) as? [String: Any],
          payload["transactionIdentifier"] as? String == entry else { throw ConsumerError.history }
    let key = try P256.Signing.PublicKey(x963Representation: Data([4]) + decode(enrolled["x"]) + decode(enrolled["y"]))
    let signature = try P256.Signing.ECDSASignature(rawRepresentation: decode(parts[2]))
    let message = Data((parts[0] + "." + parts[1]).utf8)
    guard key.isValidSignature(signature, for: message),
          !key.isValidSignature(signature, for: message + Data([0])) else { throw ConsumerError.history }
}

private struct VerifierResult: Decodable { let fields: [String] }
private enum ConsumerError: Error { case fixture, identity, issuance, review, presentation, operation, extensionResult, history }
