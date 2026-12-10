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
            if missingSavedCount > 0 || receipt?.detailsError != nil {
                let retryMessage = receipt?.pendingReview == nil ? nil : receipt?.detailsError
                Text(retryMessage ?? String(localized: "Saved credential details are unavailable. Refresh status to check your wallet.", bundle: .module))
                    .foregroundStyle(.red).accessibilityIdentifier("issuance-missing-details")
            }
            if !saved.isEmpty || missingSavedCount > 0 {
                WalletSection(String(format: String(localized: "Saved · %d", bundle: .module), saved.count + missingSavedCount)) {
                    VStack(spacing: 0) {
                        ForEach(saved, id: \.id) { credential in
                            SavedCredentialRow(credential: credential, revision: credentialRevision, loadCredential: loadCredential)
                            if credential.id != saved.last?.id { Divider() }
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
            if let problem = receipt?.problem {
                WalletSection(String(localized: "Receiving incomplete", bundle: .module)) {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(problem.message)
                        if let failure = problem.targetFailure {
                            if !failure.notAttempted.isEmpty {
                                Text(String(format: String(localized: "Not attempted: %d", bundle: .module), failure.notAttempted.count))
                            }
                        }
                        if shouldAskIssuer(problem) {
                            Text("Contact the issuer about a new offer for failed or unattempted items.", bundle: .module)
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    }.padding(16).frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            if busy { ProgressView().accessibilityIdentifier("issuance-progress") }
        }
    }

    private func shouldAskIssuer(_ problem: IssuanceFailure) -> Bool {
        guard problem.targetFailure != nil, problem.retry == nil else { return false }
        switch problem.code {
        case .authorizationFailed, .issuerResponse, .issuerMetadata, .invalidInput, .invalidSession, .protocol:
            return true
        default:
            return false
        }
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
        Button {
            retainReceipt()
            detailsOpen = true
        } label: {
            HStack {
                CredentialSummaryRow(summary: .stored(from: credential))
                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(.tint)
            }.padding(16).contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityIdentifier("issuance-saved-\(credential.id)")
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
                Text(String(format: String(localized: "Allow %lld seconds between checks.", bundle: .module), interval))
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
        case .remoteOutcomeUncertain: return String(localized: "The request is still running or its response was lost. It cannot safely be repeated.", bundle: .module)
        case .storageOutcomeUncertain: return String(localized: "Saving is in progress or was interrupted. Another operation cannot safely take over.", bundle: .module)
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
