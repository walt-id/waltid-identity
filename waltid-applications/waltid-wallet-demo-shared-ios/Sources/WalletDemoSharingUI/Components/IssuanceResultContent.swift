import SwiftUI
import WalletSDK

private struct RetainWalletReceiptKey: EnvironmentKey {
    static let defaultValue: () -> Void = {}
}

public extension EnvironmentValues {
    /// An explicit receipt action cancels idle dismissal before it changes the visible page.
    var retainWalletReceipt: () -> Void {
        get { self[RetainWalletReceiptKey.self] }
        set { self[RetainWalletReceiptKey.self] = newValue }
    }
}

public struct IssuanceResultContent: View {
    private let receipt: IssuanceResultSummary?
    private let saved: [CredentialSummary]
    private let credentialRevision: UInt
    private let loadCredential: (String) async throws -> Credential?
    private let pending: [DeferredCredential]
    private let busy: Bool
    private let onResume: (DeferredCredential) -> Void
    private let missingSavedCount: Int

    public init(receipt: IssuanceResultSummary?, summaries: [CredentialSummary], credentialRevision: UInt, pending: [DeferredCredential], busy: Bool,
                missingSavedCount: Int = 0, loadCredential: @escaping (String) async throws -> Credential?,
                onResume: @escaping (DeferredCredential) -> Void) {
        self.receipt = receipt
        self.saved = summaries
        self.credentialRevision = credentialRevision
        self.loadCredential = loadCredential
        self.pending = pending
        self.busy = busy
        self.onResume = onResume
        self.missingSavedCount = missingSavedCount
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if let issuer = receipt?.issuer { IssuanceIssuerSection(issuer: issuer) }
            if !saved.isEmpty || missingSavedCount > 0 {
                WalletSection(String(format: String(localized: "Saved · %d", bundle: .module), saved.count + missingSavedCount)) {
                    VStack(spacing: 0) {
                        ForEach(saved, id: \.id) { credential in
                            SavedCredentialRow(credential: credential, revision: credentialRevision, loadCredential: loadCredential)
                            if credential.id != saved.last?.id || missingSavedCount > 0 { Divider() }
                        }
                        if missingSavedCount > 0 {
                            Text(String(format: missingSavedCount == 1
                                ? String(localized: "Details for %d saved credential couldn’t be loaded.", bundle: .module)
                                : String(localized: "Details for %d saved credentials couldn’t be loaded.", bundle: .module), missingSavedCount))
                                .foregroundStyle(.red).frame(maxWidth: .infinity, alignment: .leading).padding(16)
                                .accessibilityIdentifier("issuance-missing-details")
                        }
                    }
                }
            }
            if !pending.isEmpty {
                WalletSection(String(format: String(localized: "Pending · %d", bundle: .module), pending.count)) {
                    VStack(spacing: 0) {
                        ForEach(pending, id: \.id) { credential in
                            PendingCredentialRow(credential: credential, busy: busy, onResume: onResume)
                            if credential.id != pending.last?.id { Divider() }
                        }
                    }
                }
            }
            if let problem = receipt?.problem,
               !isShownInPending(problem) || !(problem.targetFailure?.notAttempted.isEmpty ?? true) {
                WalletSection(String(localized: "Receiving incomplete", bundle: .module)) {
                    VStack(alignment: .leading, spacing: 8) {
                        if !isShownInPending(problem) {
                            Text(problem.code == .remoteOutcomeUncertain ? String(localized: "No confirmed reply. Check with the issuer before requesting again.", bundle: .module)
                            : problem.code == .storageOutcomeUncertain ? String(localized: "Saving is unconfirmed. Refresh status.", bundle: .module) : problem.message)
                        }
                        if let failure = problem.targetFailure {
                            if problem.code != .remoteOutcomeUncertain && problem.code != .storageOutcomeUncertain {
                                Text(String(format: String(localized: "Failed · %d", bundle: .module), 1))
                            }
                            if !failure.notAttempted.isEmpty {
                                Text(String(format: String(localized: "Not attempted · %d", bundle: .module), failure.notAttempted.count))
                            }
                        }
                        if shouldAskIssuer(problem) {
                            Text(pending.isEmpty ? String(localized: "Ask the issuer for a new offer for the remaining items.", bundle: .module)
                                 : String(localized: "Ask the issuer for a new offer for the failed and unattempted items.", bundle: .module))
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    }.padding(16).frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            if receipt?.pendingReview != nil, let message = receipt?.detailsError {
                Text(message).foregroundStyle(.red)
            }
            if busy { ProgressView().accessibilityIdentifier("issuance-progress") }
        }
    }

    private func isShownInPending(_ problem: IssuanceFailure) -> Bool {
        (problem.code == .remoteOutcomeUncertain && pending.contains { $0.status == .remoteOutcomeUncertain })
            || (problem.code == .storageOutcomeUncertain && pending.contains { $0.status == .storageOutcomeUncertain })
    }

    private func shouldAskIssuer(_ problem: IssuanceFailure) -> Bool {
        guard problem.targetFailure != nil, problem.retry == nil else { return false }
        switch problem.code {
        case .network, .crypto, .authorizationFailed, .issuerResponse, .issuerMetadata, .invalidInput, .invalidSession, .protocol:
            return true
        default:
            return false
        }
    }
}

public struct CredentialSummaryLink: View {
    let summary: CredentialCardSummary
    let open: () -> Void

    public init(summary: CredentialCardSummary, open: @escaping () -> Void) {
        self.summary = summary
        self.open = open
    }

    public var body: some View {
        Button(action: open) {
            HStack {
                CredentialSummaryRow(summary: summary)
                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(.tint)
                    .accessibilityHidden(true)
            }.padding(16).contentShape(Rectangle())
        }.buttonStyle(.plain)
    }
}

private struct SavedCredentialRow: View {
    let credential: CredentialSummary
    let revision: UInt
    let loadCredential: (String) async throws -> Credential?
    @State private var detailsOpen = false
    @Environment(\.walletReviewNavigationAvailable) private var hasNavigation
    @Environment(\.retainWalletReceipt) private var retainReceipt
    var body: some View {
        CredentialSummaryLink(summary: .stored(from: credential)) {
            retainReceipt()
            detailsOpen = true
        }.accessibilityIdentifier("issuance-saved-\(credential.id)")
        .walletReviewDestination(isPresented: $detailsOpen) {
            if hasNavigation {
                WalletDetailPage(String(localized: "Credential information", bundle: .module)) {
                    information
                }
            } else {
                WalletDetailSheet(String(localized: "Credential information", bundle: .module), onDismiss: { detailsOpen = false }) {
                    information
                }
            }
        }
    }
    private var information: some View {
        SavedCredentialInformation(id: credential.id, loadCredential: loadCredential)
            .id(revision)
    }
}

private struct SavedCredentialInformation: View {
    let id: String
    let loadCredential: (String) async throws -> Credential?
    private enum LoadState { case loading, ready(CredentialDetails), unavailable }
    @State private var state = LoadState.loading

    var body: some View {
        Group {
            switch state {
            case .loading: ProgressView()
            case .ready(let details): CredentialInformationContent(details: details)
            case .unavailable: Text(String(localized: "Credential details are unavailable.", bundle: .module))
            }
        }.task {
            if let credential = try? await loadCredential(id), !Task.isCancelled {
                let details = await CredentialDisplayNormalizer.loadDetails(for: credential)
                if !Task.isCancelled { state = .ready(details) }
            } else if !Task.isCancelled { state = .unavailable }
        }
    }
}

private struct PendingCredentialRow: View {
    let credential: DeferredCredential
    let busy: Bool
    let onResume: (DeferredCredential) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            CredentialSummaryRow(summary: summary)
            if credential.status == .awaitingIssuer, let interval = credential.intervalSeconds, interval > 0 {
                Text(interval == 1
                    ? String(localized: "Allow one second between checks.", bundle: .module)
                    : String(format: String(localized: "Allow %lld seconds between checks.", bundle: .module), interval))
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if credential.canResume {
                Button(actionLabel) { onResume(credential) }
                    .buttonStyle(.plain).foregroundStyle(Color.accentColor)
                    .frame(minHeight: 44).frame(maxWidth: .infinity, alignment: .trailing)
                    .disabled(busy).accessibilityIdentifier("issuance-resume-\(credential.id)")
            }
        }.padding(16).accessibilityIdentifier("issuance-pending-\(credential.id)")
    }

    private var summary: CredentialCardSummary {
        let display = StoredCredentialMetadataParser.credentialDisplay(from: credential.displayMetadataJSON, preferredLocales: Locale.preferredLanguages)
        return CredentialCardSummary(title: display?.name ?? String(localized: "Pending credential", bundle: .module),
            issuer: statusText, backgroundColor: display?.backgroundColor, backgroundImageURI: display?.backgroundImageURI,
            textColor: display?.textColor, logoURI: display?.logoURI, logoAltText: display?.logoAltText)
    }

    private var statusText: String {
        switch credential.status {
        case .awaitingIssuer: return String(localized: "The issuer is preparing your credential.", bundle: .module)
        case .awaitingLocalSave: return String(localized: "Received. Finish saving it to this wallet.", bundle: .module)
        case .remoteOutcomeUncertain: return String(localized: "No confirmed reply. Check with the issuer before requesting again.", bundle: .module)
        case .storageOutcomeUncertain: return String(localized: "Saving is unconfirmed. Refresh status.", bundle: .module)
        case .unresolved: return String(localized: "Receiving was paused. The wallet will check how to continue.", bundle: .module)
        }
    }

    private var actionLabel: String {
        switch credential.status {
        case .awaitingIssuer: return String(localized: "Check with issuer", bundle: .module)
        case .awaitingLocalSave: return String(localized: "Finish saving", bundle: .module)
        default: return String(localized: "Continue receiving", bundle: .module)
        }
    }
}
