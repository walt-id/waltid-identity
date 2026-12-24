import SwiftUI
import UniformTypeIdentifiers
import WalletSDK
import WalletDemoSharingUI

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
    private enum Failure { case general, historyTooLarge }
    @State private var failure: Failure?
    @State private var saved = false
    @State private var restore: MigrationRestore?
    @State private var pending: [MigrationRestore] = []
    @State private var step: MigrationReissuanceStep?
    @State private var offer = ""
    @State private var operation: Task<Void, Never>?

    private var validExportPassphrase: Bool { (16...128).contains(passphrase.utf8.count) }

    var body: some View {
        Form {
            if let receipt = restore {
                Section {
                    ForEach(receipt.items, id: \.item.id) { entry in
                        VStack(alignment: .leading) {
                            itemTitle(entry.item)
                            Text(label(entry.disposition)).foregroundStyle(.secondary)
                        }
                    }
                    if receipt.items.contains(where: { $0.disposition == .reissued }) {
                        Text("Importing this file again won’t repeat completed requests. If you deleted a reissued credential, ask the issuer for a replacement.")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    if let count = receipt.history?.added { Text(Self.historyLabel(count)) }
                    if let count = receipt.history?.suppressed, count > 0 { Text("Previously deleted transactions skipped: \(count)") }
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
                        Toggle(isOn: $includeHistory) {
                            Text("Include transaction history")
                            Text("Transactions: \(export.historyCount)")
                        }
                    }
                }
                if hasCredentials || export.historyCount > 0 {
                    Section {
                        Text("Use a unique passphrase of 16–128 UTF-8 bytes. Some characters use more than one byte.")
                            .font(.footnote).foregroundStyle(.secondary)
                        passwordInput(.passphrase, creating: true)
                        if !passphrase.isEmpty && !validExportPassphrase {
                            Text("Use 16–128 UTF-8 bytes. You entered \(passphrase.utf8.count).").foregroundStyle(.red)
                        }
                        passwordInput(.confirmation, creating: true)
                        if !confirmation.isEmpty && !confirmation.utf8.elementsEqual(passphrase.utf8) { Text("Enter the same passphrase in both fields.").foregroundStyle(.red) }
                    }.disabled(!hasCredentials && !includeHistory)
                } else if export.historyCount == 0 {
                    Text("No eligible credentials or history to export.")
                }
            } else if let review {
                if review.historyCount > 0 || review.items.contains(where: { $0.action == .restoreFromFile }) {
                    Text("Credentials and transactions already in this wallet will be skipped.").font(.footnote).foregroundStyle(.secondary)
                }
                if !review.items.isEmpty { Section { choices(review.items, exporting: false) } }
                if review.historyCount == 0 && review.items.allSatisfy({ $0.action == .unavailable }) {
                    Text("This file has no credentials or history this wallet can restore.")
                } else if review.historyCount > 0 {
                    Section {
                        Toggle(isOn: $history) {
                            Text("Restore transaction history")
                            Text("Transactions: \(review.historyCount)")
                        }.accessibilityIdentifier("wallet.migrationHistory")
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
                        onExport: { run { saved = false; selected = []; includeHistory = true; export = try await wallet?.reviewMigrationExport() } },
                        onImport: chooseDocument)
                    ForEach(pending) { value in
                        Button("Pending issuer requests") { run { restore = value; step = try await value.nextReissuance() } }
                    }
                    if saved { Text("Encrypted file saved") }
                }
            }
            if failure == .general { Section { Text(step == nil ? "Check the passphrase, file and available storage, then try again." :
                    "Check the issuer service and use its offer for the selected credential.").foregroundStyle(.red) } }
            if busy { ProgressView() }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) { reviewActions }
        .disabled(busy || wallet == nil)
        .navigationTitle(onboarding ? "Import wallet data" : "Import and export").navigationBarTitleDisplayMode(.inline)
        .walletFlowToolbar(onBack: onboarding ? { dismiss() } : nil, backEnabled: !busy, closeLabel: "Close")
        .fileImporter(isPresented: $picking, allowedContentTypes: [.data]) { result in
            do { source = try result.get(); failure = nil; selected = []; history = false; saved = false }
            catch { if !isCancellation(error) { failure = .general } }
        }
        .fileExporter(isPresented: $saving, document: encrypted, contentType: .data, defaultFilename: "wallet-migration.jwe") { result in
            encrypted = nil
            switch result {
            case .success: saved = true; export = nil; selected = []
            case .failure(let error): if !isCancellation(error) { failure = .general }
            }
        }
        .task {
            do { let value = try await viewModel.migrationWallet(); wallet = value; pending = try await value.pendingMigrationRestores() }
            catch { if !isCancellation(error) { failure = .general } }
        }
        .onDisappear {
            operation?.cancel(); passphrase = ""; confirmation = ""
            if let testDocument { try? FileManager.default.removeItem(at: testDocument) }
            if let review { Task { await review.discard() } }
        }
    }

    @ViewBuilder private func reviewSummary(_ summary: LocalizedStringKey, historyCount: Int) -> some View {
        if historyCount > 0 && failure == .historyTooLarge {
            Text("Transaction history is too large for this transfer. Continue without history or delete older entries and try again.").foregroundStyle(.red)
        } else {
            Text(summary).font(.subheadline)
        }
    }

    @ViewBuilder private var reviewActions: some View {
        if let review, review.historyCount > 0 || review.items.contains(where: { $0.action != .unavailable }) {
            let count = history ? review.historyCount : 0
            WalletFooter {
                reviewSummary("Selected: \(selected.count) · Transactions: \(count)", historyCount: count)
                WalletActions(primary: WalletAction(String(localized: "Restore selection"),
                    enabled: !selected.isEmpty || count > 0, identifier: "wallet.migrationApply") {
                    run {
                        let receipt = try await review.restore(itemIDs: selected, restoreHistory: count > 0)
                        self.review = nil
                        restore = receipt
                        if let onRestored {
                            onRestored(Self.importSummary(receipt.items.map(\.disposition), history: receipt.history?.added))
                        } else {
                            try await viewModel.refreshAfterMigration()
                        }
                        step = try await receipt.nextReissuance()
                    }
                })
            }
        } else if let export, export.historyCount > 0 || export.items.contains(where: { $0.action != .unavailable }) {
            let eligible = export.items.count { $0.action != .unavailable }
            let count = includeHistory ? export.historyCount : 0
            WalletFooter {
                reviewSummary("Values: \(selected.count) · References: \(eligible - selected.count) · Transactions: \(count)", historyCount: count)
                WalletActions(primary: WalletAction(String(localized: "Save encrypted file"),
                    enabled: (eligible > 0 || count > 0) && validExportPassphrase && passphrase.utf8.elementsEqual(confirmation.utf8)) {
                    run { try await stage(export) }
                })
            }
        }
    }

    private func passwordInput(_ field: PassphraseField, creating: Bool) -> some View {
        let confirming = field == .confirmation
        let showNext = creating && !confirming
        let label: LocalizedStringKey = confirming ? "Confirm passphrase" : "Passphrase"
        return SecureField(label, text: confirming ? $confirmation : $passphrase)
            .textContentType(creating ? .newPassword : .password)
            .focused($focusedField, equals: field)
            .submitLabel(showNext ? .next : .done)
            .onSubmit { focusedField = showNext ? .confirmation : nil }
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
                Text([visit.item.issuer, title(visit.item)].compactMap { $0 }.joined(separator: " · ")).font(.headline)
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
        case .unavailable(let item, let canPostpone):
            Text("\(title(item)) is unavailable. The request will stay pending.")
            if canPostpone, let restore {
                Button("Continue without this PID") { run {
                    offer = ""
                    step = try await restore.postponeUnavailable(itemID: item.id)
                } }
            }
        case .complete: Text("Restore complete")
        case nil: EmptyView()
        }
    }

    private func title(_ item: MigrationItem) -> String {
        (item.credentialName ?? item.credentialType) + (item.reviewNumber.map { " · #\($0)" } ?? "")
    }

    @ViewBuilder private func itemTitle(_ item: MigrationItem) -> some View {
        Text(title(item))
        if item.reviewNumber != nil {
            if let start = item.validFrom {
                Text("From \(Date(timeIntervalSince1970: TimeInterval(start)).formatted())").font(.footnote)
            }
            if let end = item.validUntil {
                Text("Until \(Date(timeIntervalSince1970: TimeInterval(end)).formatted())").font(.footnote)
            }
        }
    }

    private func choices(_ items: [MigrationItem], exporting: Bool) -> some View {
        ForEach(items) { item in
            let selectable = item.action != .unavailable && (!exporting || item.action == .restoreFromFile)
            let label = VStack(alignment: .leading, spacing: 4) {
                itemTitle(item)
                if let issuer = item.issuer { Text(issuer).font(.subheadline) }
                let reference = exporting && !selected.contains(item.id) && item.action == .restoreFromFile
                Text(actionLabel(reference ? .requestFromIssuer : item.action, exporting: exporting))
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if selectable {
                Toggle(isOn: Binding(get: { selected.contains(item.id) }, set: { yes in
                    if yes { selected.insert(item.id) } else { selected.remove(item.id) }
                })) { label }.accessibilityIdentifier("wallet.migrationItem." + item.credentialType + (item.reviewNumber.map { ".\($0)" } ?? ""))
            } else {
                label.accessibilityElement(children: .combine)
            }
        }
    }

    private func actionLabel(_ action: MigrationItem.Action, exporting: Bool) -> LocalizedStringKey {
        switch action {
        case .restoreFromFile: exporting ? "Include value" : "Restore from file"
        case .requestFromIssuer: exporting ? "Issuer reference only" : "Request from issuer"
        case .unavailable: "Unavailable"
        }
    }

    private static func historyLabel(_ count: Int) -> String {
        if count == 0 { return String(localized: "No new transactions") }
        if count == 1 { return String(localized: "1 transaction added") }
        return String(localized: "\(count) transactions added")
    }

    static func importSummary(_ outcomes: [MigrationItemResult.Disposition], history: Int?) -> String {
        let restored = outcomes.count { $0 == .restored }
        let pending = outcomes.count { $0 == .pending }
        let credentials: String? = if restored > 0 && pending > 0 { String(localized: "\(restored) restored · \(pending) awaiting reissuance") }
        else if restored == 1 { String(localized: "1 credential restored") }
        else if restored > 1 { String(localized: "\(restored) credentials restored") }
        else if pending > 0 { String(localized: "\(pending) awaiting reissuance") }
        else if history == nil { String(localized: "No new credentials restored") }
        else { nil }
        return [credentials, history.map { historyLabel($0) }].compactMap { $0 }.joined(separator: " · ")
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
                failure = nil
            } catch { failure = .general }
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
        failure = nil; busy = true
        operation = Task { @MainActor in
            defer { busy = false }
            do { try await work() }
            catch WalletError.historyTooLarge { failure = .historyTooLarge }
            catch { if !isCancellation(error) { failure = .general } }
        }
    }
}
