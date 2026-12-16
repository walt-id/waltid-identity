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
    @State private var rows: [WalletHistorySummary] = []
    @State private var cursor: String?
    private struct Selection: Identifiable { let id: String }
    @State private var selected: Selection?
    @State private var message: String?
    @State private var loading = false
    @AccessibilityFocusState private var focused: String?
    @State private var filters: [(type: String, label: String)] = []
    @State private var generation = 0
    @State private var clearAll = false
    private var filter: Binding<String?> {
        Binding(get: { location.route?.filter }, set: { value in
            guard value != location.route?.filter else { return }
            generation += 1
            rows = []
            cursor = nil
            message = nil
            location.route?.filter = value
            location.route?.pages = 1
            location.route?.anchor = nil
        })
    }

    var body: some View {
        WalletNavigationContainer {
            ScrollViewReader { proxy in
                HistoryList(rows: rows, focused: $focused, filters: filters, filter: filter,
                            message: message, loading: loading, close: close, clear: { clearAll = true },
                            reload: { Task { await load(reset: true) } },
                            loadMore: cursor == nil ? nil : { Task { await load(reset: false) } }) { id in
                    location.route?.entry = id
                    location.route?.anchor = id
                    location.route?.children = []
                    selected = Selection(id: id)
                }
                .confirmationDialog("Clear all history?", isPresented: $clearAll) {
                    Button("Clear history", role: .destructive) {
                        Task {
                            guard let wallet else { return }
                            do {
                                try await wallet.purgeTransactionHistory()
                                location.route?.pages = 1
                                location.route?.anchor = nil
                                await load(reset: true)
                            } catch { message = historyError(error) }
                        }
                    }
                } message: { Text(historyDeletionWarning) }
                .task(id: location.route?.filter) {
                    await load(reset: true)
                    if let anchor = location.route?.anchor { proxy.scrollTo(anchor, anchor: .center) }
                }
                .sheet(item: $selected, onDismiss: {
                    guard let owner = viewModel.historyNavigationScope, owner == location.route?.scope else { return }
                    location.route?.entry = nil
                    location.route?.children = []
                    Task { @MainActor in
                        let filter = location.route?.filter
                        await load(reset: true)
                        guard owner == location.route?.scope, filter == location.route?.filter, selected == nil else { return }
                        let anchor = location.route?.anchor
                        let target = rows.first { $0.id == anchor }?.id ?? rows.first?.id ?? "empty"
                        proxy.scrollTo(target, anchor: .center)
                        focused = target
                    }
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
        guard let scope = location.route?.scope, reset || !loading else { return }
        generation += 1
        let request = generation
        let type = location.route?.filter
        loading = true
        message = nil
        defer { if generation == request { loading = false } }
        do {
            let current: Wallet
            if let wallet { current = wallet }
            else { current = try await viewModel.migrationWallet(); wallet = current }
            if filters.isEmpty { filters = try await current.historyFilters }
            var next = reset ? nil : cursor
            var fetched: [WalletHistorySummary] = []
            let count = reset ? (location.route?.pages ?? 1) : 1
            for _ in 0..<count {
                let page = try await current.historyPage(type: type, cursor: next, limit: 32)
                guard !Task.isCancelled, generation == request, scope == location.route?.scope else { return }
                fetched += page.entries
                next = page.nextCursor
                if next == nil { break }
            }
            guard !Task.isCancelled, type == location.route?.filter else { return }
            rows = reset ? fetched : rows + fetched
            cursor = next
            if !reset { location.route?.pages += 1 }
            if let id = location.route?.entry, selected == nil {
                selected = Selection(id: id)
            }
        } catch is CancellationError {} catch {
            if generation == request { message = "Transaction history is unavailable." }
        }
    }
}

private func historyError(_ error: Error) -> String {
    if case WalletError.storageInUse = error { return "Finish or dismiss the active sharing request and try again." }
    return (error as? WalletError)?.errorDescription ?? "The wallet could not complete this action."
}

struct HistoryList: View {
    let rows: [WalletHistorySummary]
    let focused: AccessibilityFocusState<String?>.Binding
    let filters: [(type: String, label: String)]
    let filter: Binding<String?>
    let message: String?
    let loading: Bool
    let close: () -> Void
    let clear: () -> Void
    let reload: () -> Void
    let loadMore: (() -> Void)?
    let open: (String) -> Void

    var body: some View {
        List {
            Picker("Filter", selection: filter) {
                Text("All transactions").tag(nil as String?)
                ForEach(filters, id: \.type) { choice in
                    Text(choice.label).tag(Optional(choice.type)).accessibilityIdentifier("history.filter." + choice.type)
                }
            }.accessibilityIdentifier("history.filter")
            if let message {
                Text(message)
                Button("Reload history", action: reload)
            }
            if loading { ProgressView() }
            if rows.isEmpty && !loading && message == nil {
                Text("No transactions").id("empty").accessibilityFocused(focused, equals: "empty")
            }
            HistoryRows(rows: rows, focused: focused, open: open)
            if let loadMore { Button("Load more", action: loadMore).disabled(loading) }
        }.navigationTitle("Transaction history")
        .toolbar {
            ToolbarItem(placement: .navigationBarLeading) {
                Button(action: close) { Label("Back to wallet", systemImage: "chevron.backward") }
                    .accessibilityIdentifier("history.close")
            }
            ToolbarItem(placement: .navigationBarTrailing) {
                if !rows.isEmpty && filter.wrappedValue == nil {
                    Button("Clear history", role: .destructive) { clear() }.disabled(loading)
                }
            }
        }
    }
}

private struct HistoryRows: View {
    let rows: [WalletHistorySummary]
    let focused: AccessibilityFocusState<String?>.Binding
    let open: (String) -> Void
    @Environment(\.locale) private var locale
    @Environment(\.timeZone) private var zone

    private struct Day: Identifiable {
        let id: String
        let date: String
        var entries: [(row: WalletHistorySummary, time: String?)] = []
    }

    // Group adjacent days only. An older import can be the newest addition.
    private var days: [Day] {
        let dayFormat = Date.FormatStyle(date: .abbreviated, time: .omitted, locale: locale, timeZone: zone)
        let timeFormat = Date.FormatStyle(date: .omitted, time: .shortened, locale: locale, timeZone: zone)
        var days: [Day] = []
        for row in rows {
            let date = row.time.flatMap(WalletInstant.parseTimestamp).map {
                Date(timeIntervalSince1970: TimeInterval($0.epochSeconds))
            }
            let day = date?.formatted(dayFormat) ?? "Time zone unknown"
            let time = date?.formatted(timeFormat)
            if days.last?.date != day { days.append(Day(id: row.id, date: day)) }
            days[days.count - 1].entries.append((row, time))
        }
        return days
    }

    var body: some View {
        ForEach(days) { day in
            Section(header: Text(day.date).textCase(nil)) {
                ForEach(day.entries, id: \.row.id) { item in
                    let row = item.row
                    WalletNavigationRow(row.name, subtitle: item.time == nil ? [row.action, row.time].compactMap { $0 }.joined(separator: " · ") : row.action,
                                        symbol: symbol(row), trailingText: item.time) { open(row.id) }
                        .listRowInsets(EdgeInsets()).id(row.id)
                        .accessibilityIdentifier("history.row." + row.id).accessibilityFocused(focused, equals: row.id)
                }
            }
        }
    }

    private func symbol(_ row: WalletHistorySummary) -> String {
        if row.outcome == .declined || row.outcome == .cancelled { return "xmark.circle" }
        if row.outcome == .failed || row.type == "SecurityException" { return "exclamationmark.triangle" }
        switch row.type {
        case "CredentialIssuance", "CredentialReissuance": return "arrow.down.left"
        case "Presentation", "W2WPresentation": return "arrow.up.right"
        case "CredentialDeletion": return "trash"
        case "StatusListSync": return "arrow.triangle.2.circlepath"
        case "KeyLifecycle": return "key"
        case "DPAReport": return "flag"
        default: return "info.circle"
        }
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
            if target == "card:" + id || target == "technical:" + id && technicalParent == "card:" + id {
                HistoryCardView(viewModel: viewModel, wallet: wallet, origin: origin, id: id, technical: .constant(false),
                                unavailable: unavailable, openTechnical: openTechnical, technicalOnly: target.hasPrefix("technical:"))
            } else if target == "pending:" + id {
                HistoryPendingView(wallet: wallet, viewModel: viewModel, id: id, origin: origin, refreshed: viewModel.refreshAfterMigration)
            } else if allowed { event(id) }
            else if failed { Text("Transaction details are unavailable.") }
            else {
                ProgressView().task(id: target) {
                    do {
                        guard target == "event:" + id,
                              try await wallet.historyEntry(id: origin)?.entry.links.relatedID == id else {
                            if !Task.isCancelled { unavailable() }
                            return
                        }
                        allowed = true
                    } catch is CancellationError {} catch { failed = true }
                }
            }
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
    @State private var availableCopies: Set<String>?
    @State private var receipt: WalletTransactionReceipt?
    @State private var confirm = false
    @State private var busy = false
    @State private var message: String?
    @State private var sharing = false
    @State private var handedOff = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        WalletReviewScaffold(showsActions: receipt != nil) {
            if let message { Text(message).foregroundStyle(.red) }
            if let receipt {
                HistoryReviewContent(detail: receipt.review.detail)
                DisclosureGroup("Show signed data") { Text(receipt.review.signedJSON).font(.caption.monospaced()) }
                    .accessibilityIdentifier("history.signedData")
            } else if let record {
                HistoryReviewContent(detail: record.detail)
                let links = record.entry.links
                ForEach(Array(links.credentialIDs.enumerated()), id: \.element) { index, card in
                    if availableCopies?.contains(card) == true {
                        Button {
                            child("card:" + card).wrappedValue = true
                        } label: {
                            VStack(alignment: .leading) {
                                if links.credentialIDs.count > 1 { Text("View current credential · \(index + 1) of \(links.credentialIDs.count)") }
                                else { Text("View current credential") }
                                if let name = links.configurationByID[card] { Text(name).font(.caption) }
                            }
                        }.accessibilityIdentifier("history.card." + card)
                    } else if availableCopies != nil { Text("Original credential unavailable") }
                }
                ForEach(links.pendingIDs, id: \.self) { pending in
                    Button { child("pending:" + pending).wrappedValue = true } label: {
                        VStack(alignment: .leading) {
                            Text(links.awaitingSave.contains(pending) ? "Waiting to save" : "View pending issuance")
                            if let name = links.configurationByID[pending] { Text(name).font(.caption) }
                        }
                    }.accessibilityIdentifier("history.pending." + pending)
                }
                if let related = links.relatedID, !visited.contains(related) {
                    Button("View related transaction") { child("event:" + related).wrappedValue = true }
                }
                if record.detail.reportable {
                    Button(activeRequest ? "Prepare signed receipt" : "Report this request") { act {
                        receipt = try await wallet.prepareHistoryReport(id: id)
                        handedOff = false
                    } }.accessibilityIdentifier("history.prepareReport")
                }
                if !activeRequest {
                    Button("Delete entry", role: .destructive) { confirm = true }
                        .accessibilityIdentifier("history.delete")
                }
            } else if message == nil { ProgressView() }
        } actions: {
            if let receipt {
                WalletActions(primary: handedOff ? nil : WalletAction("Share signed receipt",
                    identifier: "history.shareReceipt") { act {
                        try await wallet.recordReportHandoff(reportID: receipt.reportID, handoff: .started)
                        handedOff = true
                        sharing = true
                    } },
                    secondary: WalletAction(handedOff ? "I cancelled sharing" : "Cancel report",
                        identifier: "history.cancelReport") { cancelReport(receipt) })
            }
        }
        .disabled(busy)
        .interactiveDismissDisabled(busy || (receipt != nil && !handedOff))
        .navigationBarBackButtonHidden(receipt != nil && !handedOff)
        .navigationTitle(receipt == nil ? record?.detail.title ?? "Transaction details" : "Review signed receipt")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                if depth == 0 && (receipt == nil || handedOff) {
                    Button("Close", action: close).disabled(busy).accessibilityIdentifier("history.back")
                }
            }
        }
        .walletDetailDestination(isPresented: Binding(get: { !usesStackPath && record != nil && path.indices.contains(depth) }, set: { active in
            if !usesStackPath, !active, path.indices.contains(depth) { path = Array(path.prefix(depth)) }
        })) {
            if let links = record?.entry.links, path.indices.contains(depth) {
                let target = path[depth]
                if let card = links.credentialIDs.first(where: { target == "card:" + $0 }) {
                    HistoryCardView(viewModel: viewModel, wallet: wallet, origin: id, id: card, technical: child("technical:" + card, level: depth + 1),
                        unavailable: { path = Array(path.prefix(depth)); message = "Original credential unavailable" })
                } else if let pending = links.pendingIDs.first(where: { target == "pending:" + $0 }) {
                    HistoryPendingView(wallet: wallet, viewModel: viewModel, id: pending, origin: id, refreshed: refreshPendingOutcome)
                } else if let related = links.relatedID, !visited.contains(related), target == "event:" + related {
                    AnyView(HistoryEventScreen(wallet: wallet, viewModel: viewModel, id: related,
                        visited: visited.union([related]), removed: removed, close: close, path: $path, depth: depth + 1))
                }
            }
        }
        .task(id: viewModel.credentialRevision) { do {
            try await loadRecord()
            if let record, path.indices.contains(depth) {
                let links = record.entry.links
                let valid = (availableCopies ?? []).map { "card:" + $0 }
                    + links.pendingIDs.map { "pending:" + $0 }
                    + [links.relatedID].compactMap { $0 }.filter { !visited.contains($0) }.map { "event:" + $0 }
                if !valid.contains(path[depth]) { path = Array(path.prefix(depth)); message = "Related item no longer available." }
            } else if record == nil { removed(id); dismiss() }
        } catch is CancellationError {} catch { message = historyError(error) } }
        .confirmationDialog("Delete this entry from this wallet and future exports?", isPresented: $confirm) {
            Button("Delete entry", role: .destructive) { act {
                do { _ = try await wallet.purgeHistoryEntry(id: id); removed(id); dismiss() }
                catch { message = historyError(error) }
            } }
            Button("Cancel", role: .cancel) {}
        } message: { Text(historyDeletionWarning) }
        .sheet(isPresented: $sharing) {
            if let receipt {
                ReceiptActivity(text: receipt.jws) { cancelled in
                    sharing = false
                    if cancelled { cancelReport(receipt) }
                }
            }
        }
    }

    @MainActor private func loadRecord() async throws {
        let current = try await wallet.historyEntry(id: id)
        try Task.checkCancellation()
        record = current
        availableCopies = nil
        var copies = Set<String>()
        for card in current?.entry.links.credentialIDs ?? [] {
            if try await wallet.historyCredential(entryID: id, credentialID: card) != nil { copies.insert(card) }
        }
        try Task.checkCancellation()
        availableCopies = copies
    }

    @MainActor private func refreshPendingOutcome() async throws {
        try await loadRecord()
        try await viewModel.refreshAfterMigration()
    }

    @MainActor private func cancelReport(_ selected: WalletTransactionReceipt) {
        act {
            try await wallet.recordReportHandoff(reportID: selected.reportID, handoff: .cancelled)
            if receipt?.reportID == selected.reportID { receipt = nil; handedOff = false }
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
            do { try await operation() } catch { message = historyError(error) }
        }
    }
}

private let historyDeletionWarning = "You may lose evidence needed for a complaint, including security incidents. Earlier exports and shared reports keep their copies."

private struct HistoryTime: View {
    let value: String?
    var body: some View {
        if let value {
            if let instant = WalletInstant.parseTimestamp(value) { WalletInstantText(instant, font: .caption) }
            else { Text("\(value) · offset unknown").font(.caption) }
        }
    }
}

struct HistoryReviewContent: View {
    let detail: WalletHistoryDetail.Content
    @State private var expanded = false

    var body: some View {
        Text(detail.outcome).font(.title2.bold())
        VStack(alignment: .leading) {
            HistoryTime(value: detail.time)
            Text(detail.source).font(.caption)
        }.foregroundStyle(.secondary)
        if let party = detail.identity {
            let identity = MetadataIdentityView(display: nil, fallbackName: party.name, supportingText: party.assurance)
            if party.rows.isEmpty {
                ReviewMetadataSection(title: party.role) { identity }
            } else {
                ExpandableMetadataCard(title: party.role, isExpanded: $expanded) { identity } details: {
                    fields(party.rows)
                }
            }
        }
        ForEach(Array(detail.sections.enumerated()), id: \.offset) { _, section in
            switch section.kind {
            case .claims:
                WalletSection("Disclosure review") {
                    ReviewInformationGroup(title: section.title) {
                        ForEach(Array(section.rows.enumerated()), id: \.offset) { index, field in
                            ClaimValueRow(item: ClaimItem(path: ClaimItemPath(id: String(index)), label: field.label,
                                                         value: .text(field.value), rawValue: nil))
                        }
                    }
                }
            case .credentials:
                WalletSection(section.title) {
                    VStack(spacing: 0) {
                        ForEach(Array(section.rows.enumerated()), id: \.offset) { index, item in
                            if index > 0 { Divider() }
                            CredentialSummaryRow(summary: CredentialCardSummary(title: item.label, issuer: item.value)).padding(16)
                        }
                    }
                }
            case .metadata:
                ReviewMetadataSection(title: section.title) { fields(section.rows) }
            }
        }
    }

    private func fields(_ rows: [WalletHistoryDetail.Row]) -> some View {
        MetadataDetailList(items: rows.map { MetadataDetailItem(label: $0.label, value: $0.value) })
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
    let wallet: Wallet
    let origin, id: String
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
            else { ProgressView() }
        }.task(id: viewModel.credentialRevision) {
            details = nil
            do {
                guard let card = try await wallet.historyCredential(entryID: origin, credentialID: id) else {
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
        ScrollView { content.padding() }.navigationTitle("Pending issuance").task {
            do {
                pending = try await current()
                if pending == nil { try await refreshed(); dismiss() }
            } catch { message = "Pending issuance unavailable" }
        }
    }

    private var content: some View {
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
        }
    }

    private func current() async throws -> DeferredCredential? {
        guard let links = try await wallet.historyEntry(id: origin)?.entry.links,
              links.pendingIDs.contains(id) else { return nil }
        return try await wallet.listDeferredIssuance().first { $0.id.rawValue == id }
    }
}
