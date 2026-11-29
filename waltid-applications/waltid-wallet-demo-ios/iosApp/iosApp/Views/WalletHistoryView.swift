import SwiftUI
import UIKit
import WalletSDK
import WalletDemoSharingUI

struct WalletHistoryView: View {
    @ObservedObject var viewModel: WalletViewModel
    let close: () -> Void
    @State private var wallet: Wallet?
    @State private var rows: [WalletHistoryEntry] = []
    @State private var cursor: String?
    @State private var filter: String?
    @State private var selected: WalletHistoryEntry?
    @State private var message: String?
    @State private var loading = false
    private let types = ["Presentation", "CredentialIssuance", "CredentialReissuance", "CredentialDeletion",
                         "DPAReport", "KeyLifecycle", "StatusListSync", "SecurityException"]

    var body: some View {
        WalletNavigationContainer {
            List {
                Picker("Filter", selection: $filter) {
                    Text("All transactions").tag(nil as String?)
                    ForEach(Array(Set(types + rows.map(\.type))).sorted(), id: \.self) { Text($0).tag(Optional($0)).accessibilityIdentifier("history.filter." + $0) }
                }.accessibilityIdentifier("history.filter")
                if let message { Text(message) }
                if rows.isEmpty && !loading { Text("No transactions") }
                ForEach(rows) { row in
                    Button { selected = row } label: {
                        VStack(alignment: .leading) {
                            Text(row.type)
                            Text([row.time, row.facts?.outcome ?? row.result].compactMap { $0 }.joined(separator: " · ")).font(.caption)
                        }
                    }.accessibilityIdentifier("history.row." + row.id)
                }
                if cursor != nil { Button("Load more") { Task { await load(reset: false) } }.disabled(loading) }
            }.navigationTitle("Transaction history")
                .toolbar { ToolbarItem(placement: .navigationBarLeading) { Button("Back", action: close).accessibilityIdentifier("history.close") } }
        }.task(id: filter) { await load(reset: true) }
        .sheet(item: $selected) { row in
            if let wallet {
                WalletNavigationContainer {
                    HistoryEventScreen(wallet: wallet, viewModel: viewModel, id: row.id, visited: [row.id],
                        removed: { id in rows.removeAll { $0.id == id }; if selected?.id == id { selected = nil } },
                        close: { selected = nil })
                }
            }
        }
    }

    @MainActor private func load(reset: Bool) async {
        let type = filter
        loading = true
        defer { if type == filter { loading = false } }
        do {
            let current: Wallet
            if let wallet { current = wallet }
            else { current = try await viewModel.migrationWallet(); wallet = current }
            let page = try await current.historyPage(type: type, cursor: reset ? nil : cursor, limit: 32)
            guard !Task.isCancelled, type == filter else { return }
            rows = reset ? page.entries : rows + page.entries
            cursor = page.nextCursor
        } catch is CancellationError {} catch { message = "Transaction history is unavailable." }
    }
}

struct ActiveRequestHistory: View {
    @ObservedObject var viewModel: WalletViewModel
    let id: String
    let close: () -> Void
    @State private var wallet: Wallet?
    @State private var failed = false

    var body: some View {
        WalletNavigationContainer {
            if let wallet {
                HistoryEventScreen(wallet: wallet, viewModel: viewModel, id: id, visited: [id],
                                   removed: { _ in close() }, close: close, activeRequest: true)
            } else if failed {
                Text("Transaction history is unavailable.").toolbar { Button("Close", action: close) }
            } else { ProgressView() }
        }.task {
            do { wallet = try await viewModel.migrationWallet() } catch { failed = true }
        }
    }
}

private struct HistoryEventScreen: View {
    let wallet: Wallet
    @ObservedObject var viewModel: WalletViewModel
    let id: String
    let visited: Set<String>
    let removed: (String) -> Void
    let close: () -> Void
    var activeRequest = false
    @State private var record: WalletHistoryDetail?
    @State private var receipt: WalletTransactionReceipt?
    @State private var confirm = false
    @State private var busy = false
    @State private var message: String?
    @State private var sharing = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        List {
            if let message { Text(message) }
            if let record {
                Section {
                    ForEach(Array(record.detail.rows.enumerated()), id: \.offset) { _, fact in
                        VStack(alignment: .leading) { Text(fact.label).font(.caption); Text(fact.value) }
                    }
                }
                ForEach(record.entry.links.credentialIds, id: \.self) { card in
                    if viewModel.credentials.contains(where: { $0.id == card }) {
                        NavigationLink("View current credential") { HistoryCardView(viewModel: viewModel, id: card) }
                            .accessibilityIdentifier("history.card." + card)
                    } else { Text("Original credential unavailable") }
                }
                ForEach(Array(Set(record.entry.links.pendingIds + [record.entry.links.pendingId].compactMap { $0 })).sorted(), id: \.self) { pending in
                    NavigationLink("View pending issuance") {
                        HistoryPendingView(wallet: wallet, id: pending, origin: id, refreshed: refreshPendingOutcome)
                    }
                        .accessibilityIdentifier("history.pending." + pending)
                }
                if let related = record.entry.links.relatedId, !visited.contains(related) {
                    NavigationLink("View related transaction") {
                        AnyView(HistoryEventScreen(wallet: wallet, viewModel: viewModel, id: related,
                            visited: visited.union([related]), removed: removed, close: close))
                    }
                }
                if record.detail.reportable {
                    if let receipt {
                        Text("Review the selected transaction above before sharing its signed receipt.")
                        Button("Share signed receipt") { act {
                            if let report = receipt.reportId { try await wallet.recordReportHandoff(reportID: report, cancelled: false) }
                            sharing = true
                        } }
                    } else {
                        Button(activeRequest ? "Prepare signed receipt" : "Report this request") { act { receipt = try await wallet.prepareHistoryReport(id: id) } }
                    }
                }
                Button("Delete entry", role: .destructive) { confirm = true }
            }
        }.disabled(busy).navigationTitle(record?.detail.title ?? "Transaction details").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .navigationBarTrailing) { Button("Close", action: close).accessibilityIdentifier("history.back") } }
        .task { do {
            record = try await wallet.historyEntry(id: id)
            if record == nil { removed(id); dismiss() }
        } catch { message = "Transaction details are unavailable." } }
        .confirmationDialog("Delete this entry from this wallet and future exports?", isPresented: $confirm) {
            Button("Delete entry", role: .destructive) { act { _ = try await wallet.purgeHistoryEntry(id: id); removed(id); dismiss() } }
            Button("Cancel", role: .cancel) {}
        }.sheet(isPresented: $sharing) {
            if let receipt {
                ReceiptActivity(text: receipt.jws) { cancelled in
                    sharing = false
                    if cancelled, let report = receipt.reportId {
                        act { try await wallet.recordReportHandoff(reportID: report, cancelled: true) }
                    }
                }
            }
        }
    }

    @MainActor private func refreshPendingOutcome() async throws {
        record = try await wallet.historyEntry(id: id)
        try await viewModel.refreshHistoryCredentials()
    }

    @MainActor private func act(_ operation: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        Task { defer { busy = false }
            do { try await operation() } catch { message = "The wallet could not complete this action." }
        }
    }
}

private struct ReceiptActivity: UIViewControllerRepresentable {
    let text: String
    let finished: (Bool) -> Void
    func makeUIViewController(context: Context) -> UIActivityViewController {
        let activity = UIActivityViewController(activityItems: [text], applicationActivities: nil)
        activity.completionWithItemsHandler = { _, completed, _, error in finished(!completed && error == nil) }
        return activity
    }
    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}

private struct HistoryCardView: View {
    @ObservedObject var viewModel: WalletViewModel
    let id: String
    @State private var details: CredentialDetails?
    var body: some View {
        Group { if let details { ScrollView { CredentialDetailsView(details: details).padding() } }
            else { Text("Original credential unavailable") }
        }.task(id: viewModel.credentials) {
            details = nil
            guard let card = viewModel.credentials.first(where: { $0.id == id }) else { return }
            let snapshot = await CredentialDisplayNormalizer.details(for: [card])
            if !Task.isCancelled { details = snapshot.first }
        }
    }
}

private struct HistoryPendingView: View {
    let wallet: Wallet
    let id, origin: String
    let refreshed: @MainActor () async throws -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var pending: DeferredCredential?
    @State private var message: String?
    @State private var busy = false

    var body: some View {
        VStack(alignment: .leading) {
            if let message { Text(message) }
            if let pending {
                IssuanceResultContent(receipt: nil, saved: [], pending: [pending], busy: busy) { item in
                    guard !busy else { return }
                    busy = true
                    Task { @MainActor in
                        defer { busy = false }
                        do {
                            if try await current()?.id == item.id {
                                _ = try await wallet.resumeDeferredIssuance(item.id)
                            }
                            try await refreshed()
                            dismiss()
                        } catch { message = "The wallet could not complete this action." }
                    }
                }
            }
        }.navigationTitle("Pending issuance").task {
            do {
                pending = try await current()
                if pending == nil { try await refreshed(); dismiss() }
            } catch { message = "Pending issuance unavailable" }
        }
    }

    private func current() async throws -> DeferredCredential? {
        guard let links = try await wallet.historyEntry(id: origin)?.entry.links,
              links.pendingId == id || links.pendingIds.contains(id) else { return nil }
        return try await wallet.listDeferredIssuance().first { $0.id.rawValue == id }
    }
}
