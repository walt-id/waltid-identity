import SwiftUI
import UniformTypeIdentifiers
import WalletSDK

private struct EncryptedWalletFile: FileDocument {
    static let readableContentTypes: [UTType] = [.data]
    let contents: Data
    init(contents: Data) { self.contents = contents }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        contents = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: contents) }
}

struct WalletMigrationMenu: View {
    let onboarding: Bool
    let onExport: () -> Void
    let onImport: () -> Void

    var body: some View {
        if !onboarding { Button("Export wallet data", action: onExport).accessibilityIdentifier("wallet.migrationExport") }
        Button(onboarding ? "Choose file" : "Import wallet data", action: onImport).accessibilityIdentifier("wallet.migrationImport")
    }
}

struct WalletMigrationView: View {
    @ObservedObject var viewModel: WalletViewModel
    var onRestored: ((String) -> Void)? = nil
    private var onboarding: Bool { onRestored != nil }
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    private enum PassphraseField { case passphrase, confirmation }
    @FocusState private var focusedField: PassphraseField?
    @State private var wallet: Wallet?
    @State private var source: URL?
    @State private var testDocument: URL?
    @State private var export: MigrationExportReview?
    @State private var review: MigrationImportReview?
    @State private var selected: Set<String> = []
    @State private var history = false
    @State private var includeHistory = true
    @State private var passphrase = ""
    @State private var confirmation = ""
    @State private var encrypted: EncryptedWalletFile?
    @State private var picking = false
    @State private var saving = false
    @State private var busy = false
    @State private var failed = false
    @State private var saved = false
    @State private var restore: MigrationRestore?
    @State private var pending: [MigrationRestore] = []
    @State private var step: MigrationReissuanceStep?
    @State private var offer = ""
    @State private var operation: Task<Void, Never>?

    var body: some View {
        Form {
            if let receipt = restore {
                Section {
                    ForEach(receipt.items, id: \.item.id) { entry in
                        VStack(alignment: .leading) { Text(entry.item.credentialType); Text(label(entry.disposition)).foregroundStyle(.secondary) }
                    }
                    nextStep
                }
            } else if let export {
                let hasCredentials = export.items.contains { $0.action != .unavailable }
                if !export.items.isEmpty {
                    Section {
                        if hasCredentials { Text("If you leave a value out, the file still includes its issuer reference.") }
                        choices(export.items, exporting: true)
                    }
                }
                if export.historyCount > 0 {
                    Section {
                        Text("Transactions: \(export.historyCount)")
                        Toggle("Include transaction history", isOn: $includeHistory)
                        Text("If the file is too large, you can leave history on this device.")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                }
                if hasCredentials || (export.historyCount > 0 && includeHistory) {
                    Section {
                        passwordInput(.passphrase, creating: true)
                        passwordInput(.confirmation, creating: true)
                        if !confirmation.isEmpty && confirmation != passphrase { Text("Enter the same passphrase in both fields.").foregroundStyle(.red) }
                        Button("Save encrypted file") { run { try await stage(export) } }
                            .disabled(passphrase.isEmpty || passphrase != confirmation)
                    }
                } else if export.historyCount == 0 {
                    Text("No eligible credentials or history to export.")
                }
            } else if let review {
                if !review.items.isEmpty { Section { choices(review.items, exporting: false) } }
                if review.historyCount == 0 && review.items.allSatisfy({ $0.action == .unavailable }) {
                    Text("This file has no credentials or history this wallet can restore.")
                } else {
                    Section {
                        let withHistory = review.historyCount > 0 && history
                        if review.historyCount > 0 {
                            Text("Transactions: \(review.historyCount)")
                            Toggle("Restore transaction history", isOn: $history).accessibilityIdentifier("wallet.migrationHistory")
                        }
                        Button("Restore selection") { run {
                            let receipt = try await review.restore(itemIDs: selected, restoreHistory: withHistory)
                            self.review = nil
                            restore = receipt
                            if let onRestored {
                                onRestored(Self.importSummary(receipt.items.map(\.disposition), history: withHistory))
                            } else {
                                try await viewModel.refreshAfterMigration()
                            }
                            step = try await receipt.nextReissuance()
                        } }.disabled(selected.isEmpty && !withHistory).accessibilityIdentifier("wallet.migrationApply")
                    }
                }
            } else if let source {
                Section {
                    passwordInput(.passphrase, creating: false)
                    Button("Unlock file") { run {
                        guard let wallet else { return }
                        let access = source.startAccessingSecurityScopedResource()
                        defer { if access { source.stopAccessingSecurityScopedResource() }; passphrase = "" }
                        review = try await wallet.previewMigrationImport(from: source, passphrase: passphrase)
                        self.source = nil
                    } }.disabled(passphrase.isEmpty).accessibilityIdentifier("wallet.migrationUnlock")
                }
            } else {
                Section {
                    WalletMigrationMenu(onboarding: onboarding,
                        onExport: { run { saved = false; export = try await wallet?.reviewMigrationExport() } },
                        onImport: chooseDocument)
                    ForEach(pending) { value in
                        Button("Pending issuer requests") { run { restore = value; step = try await value.nextReissuance() } }
                    }
                    if saved { Text("Encrypted file saved") }
                }
            }
            if failed { Section { Text(step == nil ? "Check the passphrase, file and available storage, then try again." :
                    "Check the issuer service and use its offer for the selected credential.").foregroundStyle(.red) } }
            if busy { ProgressView() }
        }
        .disabled(busy || wallet == nil)
        .navigationTitle(onboarding ? "Import wallet data" : "Import and export").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { if onboarding { Button("Close") { dismiss() } } } }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.data]) { result in
            do { source = try result.get(); failed = false; selected = []; history = false; saved = false }
            catch { if !isCancellation(error) { failed = true } }
        }
        .fileExporter(isPresented: $saving, document: encrypted, contentType: .data, defaultFilename: "wallet-migration.jwe") { result in
            encrypted = nil
            switch result {
            case .success: saved = true; export = nil; selected = []
            case .failure(let error): if !isCancellation(error) { failed = true }
            }
        }
        .task {
            do { let value = try await viewModel.migrationWallet(); wallet = value; pending = try await value.pendingMigrationRestores() }
            catch { if !isCancellation(error) { failed = true } }
        }
        .onDisappear {
            operation?.cancel(); passphrase = ""; confirmation = ""
            if let testDocument { try? FileManager.default.removeItem(at: testDocument) }
            if let review { Task { await review.discard() } }
        }
    }

    private func passwordInput(_ field: PassphraseField, creating: Bool) -> some View {
        let confirming = field == .confirmation
        let label: LocalizedStringKey = confirming ? "Confirm passphrase" : "Passphrase"
        return SecureField(label, text: confirming ? $confirmation : $passphrase)
            .textContentType(creating ? .newPassword : .password)
            .focused($focusedField, equals: field)
            .frame(minHeight: 44)
            .contentShape(Rectangle())
            .onTapGesture { focusedField = field }
            .accessibilityLabel(label)
            .accessibilityIdentifier(confirming ? "wallet.migrationConfirmation" : "wallet.migrationPassword")
    }

    @ViewBuilder private var nextStep: some View {
        switch step {
        case .visitIssuer(let visit):
            if onboarding { Text("Finish setting up the signing key to request credentials.") }
            else {
                Text([visit.item.issuer, visit.item.credentialType].compactMap { $0 }.joined(separator: " · ")).font(.headline)
                Button("Visit issuer") { run {
                    openURL(try await visit.begin())
                } }
                TextField("Credential offer from issuer", text: $offer).textInputAutocapitalization(.never).autocorrectionDisabled()
                Button("Review issuer offer") { run {
                    guard let url = URL(string: offer) else { throw WalletError.invalidInput("Choose the issuer offer") }
                    let session = try await visit.reviewOffer(.init(offer: url))
                    viewModel.reviewMigrationIssuance(session)
                } }.disabled(offer.isEmpty)
            }
        case .reviewOffer(let session): Button("Review issuer offer") { viewModel.reviewMigrationIssuance(session) }.disabled(onboarding)
        case .resumeDeferred(let id):
            Button("Resume issuance") { run {
                try await viewModel.resumeMigrationIssuance(id)
            } }.disabled(onboarding)
        case .awaitingIssuance: Text("Return to issuance to finish the pending request.")
        case .unavailable: Text("Unavailable")
        case .complete: Text("Restore complete")
        case nil: EmptyView()
        }
    }

    private func choices(_ items: [MigrationItem], exporting: Bool) -> some View {
        ForEach(items) { item in
            let selectable = item.action != .unavailable && (!exporting || item.action == .restoreFromFile)
            Toggle(isOn: Binding(get: { selected.contains(item.id) }, set: { yes in
                if yes { selected.insert(item.id) } else { selected.remove(item.id) }
            })) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(item.credentialType)
                    if let issuer = item.issuer { Text(issuer).font(.subheadline) }
                    Text(actionLabel(item.action, exporting: exporting)).font(.footnote).foregroundStyle(.secondary)
                }
            }.disabled(!selectable).accessibilityIdentifier("wallet.migrationItem." + item.credentialType)
        }
    }

    private func actionLabel(_ action: MigrationItem.Action, exporting: Bool) -> LocalizedStringKey {
        switch action {
        case .restoreFromFile: exporting ? "Include value" : "Restore from file"
        case .requestFromIssuer: exporting ? "Issuer reference only" : "Request from issuer"
        case .unavailable: "Unavailable"
        }
    }

    static func importSummary(_ outcomes: [MigrationItemResult.Disposition], history: Bool) -> String {
        let restored = outcomes.count { $0 == .restored }
        let pending = outcomes.count { $0 == .pending }
        if restored > 0 && pending > 0 { return String(localized: "\(restored) restored · \(pending) awaiting reissuance") }
        if restored == 1 { return String(localized: "1 credential restored") }
        if restored > 1 { return String(localized: "\(restored) credentials restored") }
        if pending > 0 { return String(localized: "\(pending) awaiting reissuance") }
        return history ? String(localized: "Transaction history restored") : String(localized: "No new credentials restored")
    }

    private func label(_ disposition: MigrationItemResult.Disposition) -> LocalizedStringKey {
        switch disposition { case .restored: "Restored"; case .skipped: "Skipped"; case .pending: "Request from issuer"; case .conflict: "Conflict"; case .reissued: "Reissued" }
    }

    private func chooseDocument() {
        #if DEBUG && targetEnvironment(simulator)
        if let value = ProcessInfo.processInfo.environment["E2E_MIGRATION_DOCUMENT"],
           value.count <= 8_000_000, let data = Data(base64Encoded: value) {
            let file = FileManager.default.temporaryDirectory.appendingPathComponent("qa-" + UUID().uuidString + ".jwe")
            do {
                try data.write(to: file, options: .atomic)
                source = file
                testDocument = file
                failed = false
            } catch { failed = true }
            return
        }
        #endif
        picking = true
    }

    private func stage(_ review: MigrationExportReview) async throws {
        let path = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: path); passphrase = ""; confirmation = "" }
        try await review.export(includingValuesFor: selected, includeHistory: includeHistory, passphrase: passphrase, to: path)
        encrypted = EncryptedWalletFile(contents: try Data(contentsOf: path, options: .mappedIfSafe))
        saving = true
    }

    private func isCancellation(_ error: Error) -> Bool {
        error is CancellationError || (error as? CocoaError)?.code == .userCancelled
    }

    private func run(_ work: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        failed = false; busy = true
        operation = Task { @MainActor in
            defer { busy = false }
            do { try await work() } catch { if !isCancellation(error) { failed = true } }
        }
    }
}
