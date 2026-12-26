import SwiftUI
import UIKit
import WalletSDK
import WalletDemoSharingUI

enum HistoryTarget: Codable, Hashable {
    case event(String), card(String), technical(String), pending(String)
}

/// A return location holds only opaque local references. The cache is protected while locked
/// and excluded from backups. A wipe, wallet switch or incoming request cannot replay an action.
@MainActor
final class WalletHistoryLocation: ObservableObject {
    struct Route: Codable, Equatable {
        let scope: String
        var filter: String?
        var pages = 1
        var anchor: String?
        var entry: String?
        var children: [HistoryTarget] = []

        mutating func select(_ id: String?) {
            entry = id
            if let id { anchor = id }
            children = []
        }
    }

    @Published var route: Route? { didSet { if route != oldValue { persist() } } }

    private let file = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("wallet-history-return-v1")

    func open(scope: String) { route = Route(scope: scope) }
    func clear() { route = nil }

    func restore(scope: String) -> Bool {
        if let route, route.scope == scope { return true }
        guard let bytes = try? Data(contentsOf: file), bytes.count <= 65536,
              let saved = try? JSONDecoder().decode(Route.self, from: bytes),
              saved.scope == scope, saved.pages >= 1, Set(saved.children).count == saved.children.count else { clear(); return false }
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
            if let scope = location.route?.scope { location.route = .init(scope: scope, filter: value) }
        })
    }

    var body: some View {
        WalletNavigationContainer {
            ScrollViewReader { proxy in
                HistoryList(rows: rows, focused: $focused, filters: filters, filter: filter,
                            message: message, loading: loading, close: close, clear: wallet == nil ? nil : { clearAll = true },
                            reload: { Task { await load(reset: true) } },
                            loadMore: cursor == nil ? nil : { Task { await load(reset: false) } }) { id in
                    location.route?.select(id)
                    selected = Selection(id: id)
                }
                .confirmationDialog("Clear all history?", isPresented: $clearAll) {
                    Button("Clear history", role: .destructive) {
                        Task {
                            guard let wallet else { return }
                            do {
                                try await wallet.purgeTransactionHistory()
                                rows = []
                                cursor = nil
                                if let scope = location.route?.scope { location.open(scope: scope) }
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
                    location.route?.select(nil)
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
    let clear: (() -> Void)?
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
                if let clear, message != nil || (!rows.isEmpty && filter.wrappedValue == nil) {
                    Button("Clear history", role: .destructive, action: clear).disabled(loading)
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
                    let subtitle = [row.name == nil ? nil : row.action, item.time == nil ? row.time : nil]
                        .compactMap { $0 }.joined(separator: " · ")
                    WalletNavigationRow(row.name ?? row.action, subtitle: subtitle.isEmpty ? nil : subtitle,
                                        symbol: symbol(row), trailingText: item.time) { open(row.id) }
                        .listRowInsets(EdgeInsets()).id(row.id)
                        .accessibilityIdentifier("history.row." + row.id).accessibilityFocused(focused, equals: row.id)
                }
            }
        }
    }

    private func symbol(_ row: WalletHistorySummary) -> String {
        if row.outcome == .declined || row.outcome == .cancelled { return "xmark.circle" }
        if row.outcome == .pending { return "clock" }
        if row.outcome == .deliveryUnconfirmed { return "questionmark.circle" }
        if row.type == "SecurityException" { return "shield" }
        if row.outcome == .failed { return "exclamationmark.triangle" }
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
    @State private var path: [HistoryTarget] = []

    var body: some View {
        Group {
            if let wallet {
                HistoryNavigation(wallet: wallet, viewModel: viewModel, root: id,
                                   removed: { _ in close() }, close: close, activeRequest: true, path: $path)
            } else if failed {
                Text("Transaction history is unavailable.").historyHeader("Transaction details", close: close)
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
    @Binding var path: [HistoryTarget]
    @State private var notice: String?

    var body: some View {
        Group {
            if #available(iOS 16, *) {
                NavigationStack(path: $path) {
                    event(root, at: 0).navigationDestination(for: HistoryTarget.self) { target in
                        if let depth = path.firstIndex(of: target) { destination(target, at: depth) }
                    }
                }
            } else {
                WalletNavigationContainer { event(root, at: 0) }
            }
        }
        .alert("Transaction history", isPresented: Binding(get: { notice != nil }, set: { if !$0 { notice = nil } })) {
            Button("OK") { notice = nil }
        } message: { Text(notice ?? "") }
    }

    // Every destination checks its own link against this entry, including on restoration.
    private func origin(at depth: Int) -> String {
        if path.indices.contains(depth - 1), case let .event(id) = path[depth - 1] { return id }
        return root
    }

    private func pop(_ depth: Int) {
        if path.count > depth { path = Array(path.prefix(depth)) }
    }

    @ViewBuilder private func destination(_ target: HistoryTarget, at depth: Int) -> some View {
        let unavailable = {
            if path.indices.contains(depth), path[depth] == target {
                pop(depth)
                notice = "Related item no longer available."
            }
        }
        switch target {
        case .event(let id):
            event(id, at: depth + 1)
        case .pending(let id):
            HistoryPendingView(wallet: wallet, viewModel: viewModel, id: id, origin: origin(at: depth))
        case .card(let id):
            let technical = Binding(get: { path.last == .technical(id) }, set: { show in
                if show && path.last == target { path.append(.technical(id)) }
                if !show && path.last == .technical(id) { pop(depth + 1) }
            })
            HistoryCardView(viewModel: viewModel, wallet: wallet, origin: origin(at: depth), id: id,
                technical: technical, unavailable: unavailable)
        case .technical(let id):
            if path.indices.contains(depth - 1), path[depth - 1] == .card(id) {
                HistoryCardView(viewModel: viewModel, wallet: wallet, origin: origin(at: depth - 1), id: id,
                    technical: .constant(false), unavailable: unavailable, technicalOnly: true)
            } else { ProgressView().onAppear(perform: unavailable) }
        }
    }

    private func event(_ id: String, at depth: Int) -> AnyView {
        let screen = HistoryEventScreen(wallet: wallet, viewModel: viewModel, id: id,
            parent: depth == 0 ? nil : origin(at: depth - 1), removed: removed, close: close,
            activeRequest: activeRequest && depth == 0, path: $path, depth: depth)
        if #available(iOS 16, *) { return AnyView(screen) }
        return AnyView(screen.walletDetailDestination(isPresented: Binding(
            get: { path.indices.contains(depth) }, set: { if !$0 { pop(depth) } }
        )) {
            if path.indices.contains(depth) { destination(path[depth], at: depth) }
        })
    }
}

private struct HistoryEventScreen: View {
    let wallet: Wallet
    @ObservedObject var viewModel: WalletViewModel
    let id: String
    let parent: String?
    let removed: (String) -> Void
    let close: () -> Void
    let activeRequest: Bool
    @Binding var path: [HistoryTarget]
    let depth: Int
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
        WalletReviewScaffold(showsActions: record != nil || message != nil) {
            if let receipt {
                HistoryReviewContent(detail: receipt.review.detail, provenance: nil)
                DisclosureGroup("Show signed data") { Text(receipt.review.signedJSON).font(.caption.monospaced()) }
                    .accessibilityIdentifier("history.signedData")
            } else if let record {
                let links = record.entry.links
                HistoryReviewContent(detail: record.detail, provenance: record.entry.provenance,
                                     availableCopies: availableCopies, pending: links.pendingIDs, open: open)
                if let related = links.relatedID, related != id, related != parent, !path.contains(.event(related)) {
                    WalletNavigationRow("View related transaction") { open(.event(related)) }
                }
            } else if message == nil { ProgressView() }
        } actions: {
            if let message { Text(message).foregroundStyle(.red) }
            if let receipt {
                WalletActions(primary: handedOff ? nil : WalletAction("Share signed receipt",
                    identifier: "history.shareReceipt") {
                        message = nil
                        sharing = true
                    },
                    secondary: WalletAction(handedOff ? "I cancelled sharing" : "Cancel report",
                        identifier: "history.cancelReport") { cancelReport(receipt) })
            } else if let record {
                HistoryActions(reportable: record.detail.reportable, active: activeRequest, report: {
                    act {
                        receipt = try await wallet.prepareHistoryReport(id: id)
                        handedOff = false
                    }
                }, delete: { confirm = true })
            }
        }
        .disabled(busy)
        .interactiveDismissDisabled(busy || (receipt != nil && !handedOff))
        .navigationBarBackButtonHidden(receipt != nil && !handedOff)
        .historyHeader(receipt == nil ? record?.detail.title ?? "Transaction details" : "Review signed receipt",
                       close: depth == 0 && (receipt == nil || handedOff) ? close : nil, busy: busy)
        .task(id: viewModel.credentialRevision) {
            do {
                if let parent, try await wallet.historyEntry(id: parent)?.entry.links.relatedID != id {
                    if !Task.isCancelled { dismiss() }
                    return
                }
                let current = try await wallet.historyEntry(id: id)
                try Task.checkCancellation()
                guard let current else { removed(id); dismiss(); return }
                record = current
                availableCopies = nil
                if !current.entry.links.credentialIDs.isEmpty {
                    let copies = try await wallet.availableHistoryCredentialIDs(entryID: id)
                    if !Task.isCancelled { availableCopies = copies }
                }
            } catch is CancellationError {} catch { message = historyError(error) }
        }
        .confirmationDialog("Delete this entry from this wallet and future exports?", isPresented: $confirm) {
            Button("Delete entry", role: .destructive) { act {
                _ = try await wallet.purgeHistoryEntry(id: id)
                removed(id)
                dismiss()
            } }
            Button("Cancel", role: .cancel) {}
        } message: { Text(historyDeletionWarning) }
        .sheet(isPresented: $sharing) {
            if let receipt {
                ReceiptActivity(text: receipt.jws) { completed, error in
                    sharing = false
                    if error != nil {
                        handedOff = false
                        message = "Couldn’t share the receipt. Try again."
                    } else if !completed { cancelReport(receipt) }
                }.onAppear {
                    handedOff = true
                    Task {
                        do { try await wallet.recordReportHandoff(reportID: receipt.reportID, handoff: .started) }
                        catch { message = historyError(error) }
                    }
                }
            }
        }
    }

    @MainActor private func cancelReport(_ selected: WalletTransactionReceipt) {
        act {
            try await wallet.recordReportHandoff(reportID: selected.reportID, handoff: .cancelled)
            if receipt?.reportID == selected.reportID { receipt = nil; handedOff = false }
        }
    }

    private func open(_ target: HistoryTarget) {
        guard path.count == depth, !path.contains(target) else { return }
        path.append(target)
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

extension View {
    func historyHeader(_ title: String, close: (() -> Void)?, busy: Bool = false) -> some View {
        navigationTitle(title).navigationBarTitleDisplayMode(.inline)
            .walletFlowToolbar(onBack: close, backEnabled: !busy, closeLabel: "Close", identifier: "history.back")
    }
}

struct HistoryActions: View {
    let reportable: Bool
    let active: Bool
    let report: () -> Void
    let delete: () -> Void

    var body: some View {
        WalletActions(
            primary: reportable ? WalletAction("Prepare signed receipt", identifier: "history.prepareReport", perform: report) : nil,
            secondary: active ? nil : WalletAction("Delete entry", identifier: "history.delete", role: .destructive, perform: delete)
        )
    }
}

struct HistoryReviewContent: View {
    let detail: WalletHistoryDetail.Content
    let provenance: WalletHistoryProvenance?
    var availableCopies: Set<String>?
    var pending: [String] = []
    var open: (HistoryTarget) -> Void = { _ in }
    @State private var expanded = false

    var body: some View {
        Text(detail.outcome).font(.title2.bold())
        if let time = detail.time {
            if let instant = WalletInstant.parseTimestamp(time) {
                WalletInstantText(provenance == nil ? instant : instant.wholeSeconds, font: .caption)
                    .foregroundStyle(.secondary)
            } else { Text("\(time) · offset unknown").font(.caption).foregroundStyle(.secondary) }
        }
        if provenance != .wallet { Text(detail.source).font(.caption).foregroundStyle(.secondary) }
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
        let other = detail.sections.filter { $0.kind != .claims }
        ForEach(Array(other.enumerated()), id: \.offset) { _, section in
            if section.kind == .credentials {
                WalletSection(section.title) {
                    VStack(spacing: 0) {
                        ForEach(Array(section.rows.enumerated()), id: \.offset) { index, item in
                            if index > 0 { Divider() }
                            credential(item)
                        }
                    }
                }
            } else {
                ReviewMetadataSection(title: section.title) { fields(section.rows) }
            }
        }
        let claims = detail.sections.filter { $0.kind == .claims }
        if !claims.isEmpty {
            let singleCard = claims.count == 1 && other.contains { $0.kind == .credentials && $0.rows.count == 1 }
            WalletSection("Disclosure review") {
                VStack(spacing: 0) {
                    ForEach(Array(claims.enumerated()), id: \.offset) { _, section in
                        ReviewInformationGroup(title: singleCard ? nil : section.title) {
                            ForEach(Array(section.rows.enumerated()), id: \.offset) { index, field in
                                ClaimValueRow(item: ClaimItem(path: ClaimItemPath(id: String(index)), label: field.label,
                                                             value: .text(field.value), rawValue: nil))
                            }
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder private func credential(_ row: WalletHistoryDetail.Row) -> some View {
        let summary = CredentialCardSummary(title: row.label, issuer: row.value)
        if let id = row.linkID, pending.contains(id) {
            CredentialSummaryLink(summary: summary) { open(.pending(id)) }
                .accessibilityIdentifier("history.pending." + id)
        } else if let id = row.linkID, availableCopies?.contains(id) == true {
            CredentialSummaryLink(summary: summary) { open(.card(id)) }
                .accessibilityIdentifier("history.card." + id)
        } else {
            let unavailable = row.linkID != nil && availableCopies != nil
            CredentialSummaryRow(summary: unavailable
                ? CredentialCardSummary(title: row.label, issuer: row.value + " · original unavailable") : summary).padding(16)
        }
    }

    private func fields(_ rows: [WalletHistoryDetail.Row]) -> some View {
        MetadataDetailList(items: rows.map { MetadataDetailItem(label: $0.label, value: $0.value) })
    }
}

private struct ReceiptActivity: UIViewControllerRepresentable {
    let text: String
    let finished: (Bool, Error?) -> Void
    func makeUIViewController(context: Context) -> UIActivityViewController {
        let activity = UIActivityViewController(activityItems: [text], applicationActivities: nil)
        activity.completionWithItemsHandler = { _, completed, _, error in finished(completed, error) }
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
    var technicalOnly = false
    @State private var details: CredentialDetails?
    var body: some View {
        Group { if let details {
                if technicalOnly {
                    WalletDetailPage("Technical details") { CredentialTechnicalInformation(details: details) }
                } else if #available(iOS 16, *) {
                    ScrollView { CredentialDetailsBody(details: details, onTechnicalDetails: { technical = true }).padding() }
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
    @Environment(\.dismiss) private var dismiss
    @State private var pending: DeferredCredential?
    @State private var message: String?
    @State private var busy = false

    var body: some View {
        ScrollView { content.padding() }.navigationTitle("Pending issuance").task {
            do {
                pending = try await current()
                if pending == nil { try await viewModel.refreshAfterMigration(); dismiss() }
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
                            try await viewModel.refreshAfterMigration()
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
