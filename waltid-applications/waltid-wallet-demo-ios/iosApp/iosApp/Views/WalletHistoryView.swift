import SwiftUI
import UIKit
import WalletSDK
import WalletDemoSharingUI

/// A return location holds only opaque local references. The cache is protected while locked
/// and excluded from backups. A wipe, wallet switch or incoming request cannot replay an action.
@MainActor
final class WalletHistoryLocation: ObservableObject {
    struct Route: Codable {
        let scope: String
        var filter: String?
        var pages = 1
        var anchor: String?
        var entry: String?
        var children: [String] = []
    }

    @Published var route: Route? { didSet { persist() } }

    private let file = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("wallet-history-return-v1")

    func open(scope: String) { route = Route(scope: scope) }
    func clear() { route = nil }

    func restore(scope: String) -> Bool {
        if let route, route.scope == scope { return true }
        guard let bytes = try? Data(contentsOf: file), bytes.count <= 65536,
              let saved = try? JSONDecoder().decode(Route.self, from: bytes),
              saved.scope == scope, saved.pages >= 1 else { clear(); return false }
        route = saved
        return true
    }

    private func persist() {
        if let route, let bytes = try? JSONEncoder().encode(route) {
            try? bytes.write(to: file, options: [.atomic, .completeFileProtection])
        } else {
            try? FileManager.default.removeItem(at: file)
        }
    }
}

struct WalletHistoryView: View {
    @ObservedObject var viewModel: WalletViewModel
    @ObservedObject var location: WalletHistoryLocation
    let close: () -> Void
    @State private var wallet: Wallet?
    @State private var rows: [WalletHistoryEntry] = []
    @State private var cursor: String?
    @State private var selected: WalletHistoryEntry?
    @State private var message: String?
    @State private var loading = false
    @AccessibilityFocusState private var focused: String?
    private let types = ["Presentation", "CredentialIssuance", "CredentialReissuance", "CredentialDeletion",
                         "DPAReport", "KeyLifecycle", "StatusListSync", "SecurityException"]
    private var filter: Binding<String?> {
        Binding(get: { location.route?.filter }, set: { value in
            location.route?.filter = value
            location.route?.pages = 1
            location.route?.anchor = nil
        })
    }

    var body: some View {
        WalletNavigationContainer {
            ScrollViewReader { proxy in
                List {
                    Picker("Filter", selection: filter) {
                        Text("All transactions").tag(nil as String?)
                        ForEach(Array(Set(types + rows.map(\.type))).sorted(), id: \.self) { Text($0).tag(Optional($0)).accessibilityIdentifier("history.filter." + $0) }
                    }.accessibilityIdentifier("history.filter")
                    if let message { Text(message) }
                    if rows.isEmpty && !loading {
                        Text("No transactions").id("empty").accessibilityFocused($focused, equals: "empty")
                    }
                    ForEach(rows) { row in
                        Button {
                            location.route?.entry = row.id
                            location.route?.anchor = row.id
                            location.route?.children = []
                            selected = row
                        } label: {
                            VStack(alignment: .leading) {
                                Text(row.type)
                                Text([row.time, row.facts?.outcome ?? row.result].compactMap { $0 }.joined(separator: " · ")).font(.caption)
                            }
                        }.id(row.id).accessibilityIdentifier("history.row." + row.id).accessibilityFocused($focused, equals: row.id)
                    }
                    if cursor != nil { Button("Load more") { Task { await load(reset: false) } }.disabled(loading) }
                }.navigationTitle("Transaction history")
                    .toolbar { ToolbarItem(placement: .navigationBarLeading) { Button("Back", action: close).accessibilityIdentifier("history.close") } }
                    .task(id: location.route?.filter) {
                        await load(reset: true)
                        if let anchor = location.route?.anchor { proxy.scrollTo(anchor, anchor: .center) }
                    }
                    .sheet(item: $selected, onDismiss: {
                        guard let owner = viewModel.historyNavigationScope, owner == location.route?.scope else { return }
                        location.route?.entry = nil
                        location.route?.children = []
                        let target = location.route?.anchor ?? rows.first?.id ?? "empty"
                        proxy.scrollTo(target, anchor: .center)
                        focused = target
                    }) { row in
                        if let wallet {
                                HistoryNavigation(wallet: wallet, viewModel: viewModel, root: row.id,
                                    removed: { id in
                                        if let index = rows.firstIndex(where: { $0.id == id }) {
                                            rows.remove(at: index)
                                            location.route?.anchor = rows.isEmpty ? nil : rows[min(index, rows.count - 1)].id
                                        }
                                        if selected?.id == id { selected = nil }
                                    }, close: { selected = nil },
                                    path: Binding(get: { location.route?.children ?? [] }, set: { location.route?.children = $0 }))
                        }
                    }
            }
        }
    }

    @MainActor private func load(reset: Bool) async {
        let type = location.route?.filter
        loading = true
        defer { if type == location.route?.filter { loading = false } }
        do {
            let current: Wallet
            if let wallet { current = wallet }
            else { current = try await viewModel.migrationWallet(); wallet = current }
            var next = reset ? nil : cursor
            var fetched: [WalletHistoryEntry] = []
            let count = reset ? (location.route?.pages ?? 1) : 1
            for _ in 0..<count {
                let page = try await current.historyPage(type: type, cursor: next, limit: 32)
                fetched += page.entries
                next = page.nextCursor
                if next == nil { break }
            }
            guard !Task.isCancelled, type == location.route?.filter else { return }
            rows = reset ? fetched : rows + fetched
            cursor = next
            if !reset { location.route?.pages += 1 }
            if let id = location.route?.entry, selected == nil {
                if let entry = try await current.historyEntry(id: id)?.entry { selected = entry }
                else {
                    location.route?.entry = nil
                    location.route?.children = []
                    message = "Transaction no longer available."
                    location.route?.anchor = rows.first?.id
                }
            }
        } catch is CancellationError {} catch { message = "Transaction history is unavailable." }
    }
}

struct ActiveRequestHistory: View {
    @ObservedObject var viewModel: WalletViewModel
    let id: String
    let close: () -> Void
    @State private var wallet: Wallet?
    @State private var failed = false
    @State private var path: [String] = []

    var body: some View {
        Group {
            if let wallet {
                HistoryNavigation(wallet: wallet, viewModel: viewModel, root: id,
                                   removed: { _ in close() }, close: close, activeRequest: true, path: $path)
            } else if failed {
                Text("Transaction history is unavailable.").toolbar { Button("Close", action: close) }
            } else { ProgressView() }
        }.task {
            do { wallet = try await viewModel.migrationWallet() } catch { failed = true }
        }
    }
}

private struct HistoryNavigation: View {
    let wallet: Wallet
    @ObservedObject var viewModel: WalletViewModel
    let root: String
    let removed: (String) -> Void
    let close: () -> Void
    var activeRequest = false
    @Binding var path: [String]
    @State private var notice: String?

    var body: some View {
        if #available(iOS 16, *) {
            NavigationStack(path: $path) {
                event(root, at: 0)
                    .navigationDestination(for: String.self) { target in
                        if let depth = path.firstIndex(of: target) {
                            let parent = path.prefix(depth).last { $0.hasPrefix("event:") }.map { String($0.dropFirst(6)) } ?? root
                            HistoryStackChild(wallet: wallet, viewModel: viewModel, origin: parent, target: target,
                                technicalParent: depth > 0 ? path[depth - 1] : nil,
                                openTechnical: { card in
                                    let route = "technical:" + card
                                    if path.last == "card:" + card { path.append(route) }
                                }, unavailable: {
                                    if path.indices.contains(depth), path[depth] == target {
                                        path = Array(path.prefix(depth))
                                        notice = "Related item no longer available."
                                    }
                                }, event: { id in AnyView(event(id, at: depth + 1)) })
                        }
                    }
            }.alert("Transaction history", isPresented: Binding(get: { notice != nil }, set: { if !$0 { notice = nil } })) {
                Button("OK") { notice = nil }
            } message: { Text(notice ?? "") }
        } else {
            WalletNavigationContainer {
                HistoryEventScreen(wallet: wallet, viewModel: viewModel, id: root, visited: [root], removed: removed,
                    close: close, activeRequest: activeRequest, path: $path)
            }
        }
    }

    private func event(_ id: String, at depth: Int) -> HistoryEventScreen {
        let ancestors = path.prefix(depth).filter { $0.hasPrefix("event:") }.map { String($0.dropFirst(6)) }
        return HistoryEventScreen(wallet: wallet, viewModel: viewModel, id: id, visited: Set([root] + ancestors),
            removed: removed, close: close, activeRequest: activeRequest && depth == 0, path: $path, depth: depth, usesStackPath: true)
    }
}

private struct HistoryStackChild: View {
    let wallet: Wallet
    @ObservedObject var viewModel: WalletViewModel
    let origin, target: String
    let technicalParent: String?
    let openTechnical: (String) -> Void
    let unavailable: () -> Void
    let event: (String) -> AnyView
    @State private var allowed = false
    @State private var failed = false

    var body: some View {
        let id = String(target.drop { $0 != ":" }.dropFirst())
        Group {
            if allowed {
                if target.hasPrefix("card:") || target.hasPrefix("technical:") {
                    HistoryCardView(viewModel: viewModel, id: id, technical: .constant(false), unavailable: unavailable,
                        openTechnical: openTechnical, technicalOnly: target.hasPrefix("technical:"))
                } else if target.hasPrefix("pending:") {
                    HistoryPendingView(wallet: wallet, viewModel: viewModel, id: id, origin: origin, refreshed: viewModel.refreshAfterMigration)
                } else if target.hasPrefix("event:") { event(id) }
            } else if failed { Text("Transaction details are unavailable.") } else { ProgressView() }
        }.task(id: target) {
            do {
                guard let links = try await wallet.historyEntry(id: origin)?.entry.links else { unavailable(); return }
                switch target {
                case "card:" + id: allowed = links.credentialIds.contains(id)
                case "technical:" + id: allowed = technicalParent == "card:" + id && links.credentialIds.contains(id)
                case "pending:" + id: allowed = links.pendingId == id || links.pendingIds.contains(id)
                case "event:" + id: allowed = links.relatedId == id
                default: allowed = false
                }
                if !allowed { unavailable() }
            } catch is CancellationError {} catch { failed = true }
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
    @Binding var path: [String]
    var depth = 0
    var usesStackPath = false
    @State private var record: WalletHistoryDetail?
    @State private var receipt: WalletTransactionReceipt?
    @State private var confirm = false
    @State private var busy = false
    @State private var message: String?
    @State private var sharing = false
    @State private var handedOff = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        List {
            if let message { Text(message) }
            if let record {
                Section {
                    ForEach(Array((receipt?.review?.rows ?? record.detail.rows).enumerated()), id: \.offset) { _, fact in
                        VStack(alignment: .leading) { Text(fact.label).font(.caption); Text(fact.value) }
                    }
                }
                if receipt == nil {
                    ForEach(record.entry.links.credentialIds, id: \.self) { card in
                        if viewModel.credentials.contains(where: { $0.id == card }) {
                            Button("View current credential") { child("card:" + card).wrappedValue = true }
                                .accessibilityIdentifier("history.card." + card)
                        } else { Text("Original credential unavailable") }
                    }
                    ForEach(Array(Set(record.entry.links.pendingIds + [record.entry.links.pendingId].compactMap { $0 })).sorted(), id: \.self) { pending in
                        Button("View pending issuance") { child("pending:" + pending).wrappedValue = true }
                            .accessibilityIdentifier("history.pending." + pending)
                    }
                    if let related = record.entry.links.relatedId, !visited.contains(related) {
                        Button("View related transaction") { child("event:" + related).wrappedValue = true }
                    }
                }
                if record.detail.reportable {
                    if let receipt {
                        if let review = receipt.review {
                            DisclosureGroup("Show signed data") { Text(review.signedJson).font(.caption.monospaced()) }
                                .accessibilityIdentifier("history.signedData")
                            if !handedOff {
                                Button("Share signed receipt") { act {
                                    if let report = receipt.reportId { try await wallet.recordReportHandoff(reportID: report, cancelled: false) }
                                    handedOff = true
                                    sharing = true
                                } }.accessibilityIdentifier("history.shareReceipt")
                            }
                        } else { Text("Receipt details are unavailable.") }
                        Button(handedOff ? "I cancelled sharing" : "Cancel report") { cancelReport(receipt) }
                            .accessibilityIdentifier("history.cancelReport")
                    } else {
                        Button(activeRequest ? "Prepare signed receipt" : "Report this request") { act {
                            receipt = try await wallet.prepareHistoryReport(id: id)
                            handedOff = false
                        } }.accessibilityIdentifier("history.prepareReport")
                    }
                }
                if receipt == nil { Button("Delete entry", role: .destructive) { confirm = true } }
            }
        }.disabled(busy).navigationTitle(record?.detail.title ?? "Transaction details").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .navigationBarTrailing) { Button("Close", action: close).accessibilityIdentifier("history.back") } }
        .walletDetailDestination(isPresented: Binding(get: { !usesStackPath && record != nil && path.indices.contains(depth) }, set: { active in
            if !usesStackPath, !active, path.indices.contains(depth) { path = Array(path.prefix(depth)) }
        })) {
            if let links = record?.entry.links, path.indices.contains(depth) {
                let target = path[depth]
                if let card = links.credentialIds.first(where: { target == "card:" + $0 }) {
                    HistoryCardView(viewModel: viewModel, id: card, technical: child("technical:" + card, level: depth + 1),
                        unavailable: { path = Array(path.prefix(depth)); message = "Original credential unavailable" })
                } else if let pending = (links.pendingIds + [links.pendingId].compactMap { $0 }).first(where: { target == "pending:" + $0 }) {
                    HistoryPendingView(wallet: wallet, viewModel: viewModel, id: pending, origin: id, refreshed: refreshPendingOutcome)
                } else if let related = links.relatedId, !visited.contains(related), target == "event:" + related {
                    AnyView(HistoryEventScreen(wallet: wallet, viewModel: viewModel, id: related,
                        visited: visited.union([related]), removed: removed, close: close, path: $path, depth: depth + 1))
                }
            }
        }
        .task { do {
            record = try await wallet.historyEntry(id: id)
            if let record, path.indices.contains(depth) {
                let links = record.entry.links
                let valid = links.credentialIds.filter { card in viewModel.credentials.contains(where: { $0.id == card }) }.map { "card:" + $0 }
                    + (links.pendingIds + [links.pendingId].compactMap { $0 }).map { "pending:" + $0 }
                    + [links.relatedId].compactMap { $0 }.filter { !visited.contains($0) }.map { "event:" + $0 }
                if !valid.contains(path[depth]) { path = Array(path.prefix(depth)); message = "Related item no longer available." }
            } else if record == nil { removed(id); dismiss() }
        } catch { message = "Transaction details are unavailable." } }
        .confirmationDialog("Delete this entry from this wallet and future exports?", isPresented: $confirm) {
            Button("Delete entry", role: .destructive) { act { _ = try await wallet.purgeHistoryEntry(id: id); removed(id); dismiss() } }
            Button("Cancel", role: .cancel) {}
        }.sheet(isPresented: $sharing) {
            if let receipt {
                ReceiptActivity(text: receipt.jws) { cancelled in
                    sharing = false
                    if cancelled { cancelReport(receipt) }
                }
            }
        }
    }

    @MainActor private func refreshPendingOutcome() async throws {
        record = try await wallet.historyEntry(id: id)
        try await viewModel.refreshAfterMigration()
    }

    @MainActor private func cancelReport(_ selected: WalletTransactionReceipt) {
        act {
            if let id = selected.reportId { try await wallet.recordReportHandoff(reportID: id, cancelled: true) }
            if receipt?.reportId == selected.reportId { receipt = nil; handedOff = false }
        }
    }

    private func child(_ target: String, level: Int? = nil) -> Binding<Bool> {
        let index = level ?? depth
        return Binding(get: { path.indices.contains(index) && path[index] == target }, set: { show in
            if show, path.count >= index, !path.prefix(index).contains(target) {
                if !path.indices.contains(index) || path[index] != target { path = Array(path.prefix(index)) + [target] }
            } else if !show, path.indices.contains(index), path[index] == target {
                path = Array(path.prefix(index))
            }
        })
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
    @Binding var technical: Bool
    let unavailable: () -> Void
    var openTechnical: ((String) -> Void)?
    var technicalOnly = false
    @State private var details: CredentialDetails?
    var body: some View {
        Group { if let details {
                if technicalOnly {
                    WalletDetailPage("Technical details") { CredentialTechnicalInformation(details: details) }
                } else if let openTechnical {
                    ScrollView { CredentialDetailsBody(details: details, onTechnicalDetails: { openTechnical(id) }).padding() }
                } else { ScrollView { CredentialDetailsView(details: details, technicalPage: $technical).padding() } }
            }
            else { Text("Original credential unavailable") }
        }.task(id: viewModel.credentialRevision) {
            details = nil
            do {
                guard let card = try await viewModel.credential(id: id) else {
                    if !Task.isCancelled { unavailable() }
                    return
                }
                let snapshot = await CredentialDisplayNormalizer.loadDetails(for: card)
                if !Task.isCancelled { details = snapshot }
            } catch {
                if !Task.isCancelled { unavailable() }
            }
        }
    }
}

private struct HistoryPendingView: View {
    let wallet: Wallet
    @ObservedObject var viewModel: WalletViewModel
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
                IssuanceResultContent(receipt: nil, summaries: [], credentialRevision: viewModel.credentialRevision,
                                      pending: [pending], busy: busy, loadCredential: viewModel.credential(id:)) { item in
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
