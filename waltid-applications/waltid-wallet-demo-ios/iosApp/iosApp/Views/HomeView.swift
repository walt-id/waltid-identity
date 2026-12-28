import SwiftUI
import WalletDemoSharingUI
import WalletSDK

struct HomeView: View {
    @ObservedObject var viewModel: WalletViewModel
    @ObservedObject private var proximity: ProximityPresentationViewModel
    @State private var selectedCredentialDetailsID: String?
    @State private var showingSettings = false
    @State private var showingHistory = false
    @StateObject private var historyLocation = WalletHistoryLocation()
    @State private var returnFocusToClock = 0
    @State private var showingScanner = false
    @State private var dismissingSettings = false
    @State private var credentialCards: [CredentialCardItem] = []
    @State private var nearbySheet: NearbySheetPresentation = .idle

    init(viewModel: WalletViewModel) {
        self.viewModel = viewModel
        self.proximity = viewModel.proximityPresentation
    }

    var body: some View {
        let detailsToCheck = credentialContentVisible && viewModel.automaticStatusChecksAllowed
            ? selectedCredentialDetailsID : nil
        Group {
            if !viewModel.isReady {
                if let model = viewModel.identityScreen {
                    WalletNavigationContainer { WalletSetupView(viewModel: viewModel, model: model) }
                } else {
                    VStack(spacing: 16) {
                        if viewModel.isLoading {
                            ProgressView("Opening wallet…").accessibilityIdentifier(WalletAccessibilityID.credentialsLoading)
                        }
                        else {
                            Text(viewModel.statusMessage)
                            WalletActions(primary: WalletAction("Retry opening wallet", perform: viewModel.retryOpeningWallet))
                        }
                    }.padding(24).frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            } else { credentialsContent }
        }
        .sheet(isPresented: Binding(get: { showingTaskSheet }, set: { if !$0 { returnHome() } })) {
            Group {
                if showingOnlineFlow {
                    Group {
                        switch viewModel.selectedTab {
                        case .receive: ReceiveView(viewModel: viewModel, onBack: returnHome)
                        case .present: PresentView(viewModel: viewModel, onBack: returnHome)
                        case .credentials: EmptyView()
                        }
                    }
                    .walletSheetSizing()
                    #if DEBUG
                    .overlay(alignment: .topTrailing) {
                        MockOperationControl(label: "Continue mock operation", identifier: "wallet.test.completeJourneyStep",
                                             gate: MockOperationGate.journey)
                    }
                    #endif
                } else {
                    // Keep the system's large sheet while switching between camera and
                    // keyboard input; keyboard avoidance must not race content resizing.
                    WalletScanView(onBack: returnHome, onOpen: openLink)
                }
            }
            .interactiveDismissDisabled(showingOnlineFlow && (!viewModel.canDismissExternalFlow || viewModel.awaitingSigning))
        }
        .sheet(isPresented: Binding(get: { nearbySheet.isPresented }, set: { if !$0 { dismissNearbySheet() } }),
            onDismiss: nearbySheetDidDismiss) {
            PresentView(viewModel: viewModel, onBack: returnHome, nearbySheet: true)
                .interactiveDismissDisabled(!proximity.canClose)
                .walletSheetSizing()
        }
        .fullScreenCover(isPresented: $showingHistory, onDismiss: { returnFocusToClock += 1 }) {
            if let scope = viewModel.historyNavigationScope, scope == historyLocation.route?.scope {
                WalletHistoryView(viewModel: viewModel, location: historyLocation, close: closeHistory)
            }
        }
        .task(id: viewModel.historyNavigationScope) {
            guard let scope = viewModel.historyNavigationScope else { showingHistory = false; return }
            if viewModel.externalFlow == nil { showingHistory = historyLocation.restore(scope: scope) }
            else { closeHistory() }
        }
        .fullScreenCover(isPresented: $showingSettings, onDismiss: { dismissingSettings = false }) {
            WalletNavigationContainer {
                SettingsView(viewModel: viewModel)
                    .toolbar {
                        ToolbarItem(placement: .navigationBarLeading) {
                            Button { showingSettings = false } label: {
                                Label("Back", systemImage: "chevron.backward")
                            }
                            .accessibilityIdentifier("wallet.settingsBack")
                        }
                    }
            }
        }
        .onChange(of: viewModel.isReady) { ready in if !ready { showingSettings = false; showingScanner = false } }
        .onChange(of: NearbySheetSessionState(active: proximity.active, entryReady: proximity.hasEntryContent,
            closing: proximity.closing)) { _ in synchronizeNearbySheet() }
        .onChange(of: viewModel.externalFlow != nil || showingOnlineFlow) { needsHome in
            if needsHome { closeHistory() }
            if needsHome && showingSettings {
                dismissingSettings = true
                showingSettings = false
            }
        }
        .task(id: viewModel.credentials) {
            credentialCards = []
            let cards = await CredentialDisplayNormalizer.cards(for: viewModel.credentials)
            guard !Task.isCancelled else { return }
            credentialCards = cards
        }
        .environment(\.credentialStatusUI, viewModel.credentialStatusUIContext)
        .onReceive(viewModel.proximityPresentation.$active) { active in
            if !active { Task { @MainActor in viewModel.scheduleCredentialStatusCheck() } }
        }
        .task(id: detailsToCheck) {
            if let detailsToCheck { await viewModel.checkCredentialStatusOnDetails(detailsToCheck) }
        }
        .task(id: canOpenStatusNotification) {
            if canOpenStatusNotification {
                viewModel.statusNotificationOpened = false
                selectedCredentialDetailsID = nil
                showingSettings = false
                showingScanner = false
                viewModel.selectedTab = .credentials
            }
        }
    }

    private var canOpenStatusNotification: Bool {
        viewModel.statusNotificationOpened && viewModel.isReady && viewModel.auth == .unlocked &&
            !viewModel.isLoading && viewModel.externalFlow == nil && viewModel.presentationPreviewResult == nil &&
            viewModel.offerPreview == nil && !proximity.active && !nearbySheet.keepsHomeVisible
    }

    private var canShowStatusNotice: Bool {
        viewModel.isReady && viewModel.auth == .unlocked && !viewModel.isLoading &&
            viewModel.selectedTab == .credentials && viewModel.presentationPreviewResult == nil &&
            viewModel.externalFlow == nil && viewModel.offerPreview == nil && credentialContentVisible &&
            selectedCredentialDetailsID == nil
    }

    private var credentialContentVisible: Bool {
        !showingSettings && !dismissingSettings && !showingTaskSheet && !nearbySheet.keepsHomeVisible &&
            !viewModel.statusNotificationOpened
    }

    private func openSettings() {
        showingSettings = true
    }

    private var showingOnlineFlow: Bool {
        viewModel.selectedTab != .credentials && !proximity.active && !nearbySheet.keepsHomeVisible
    }

    private var showingTaskSheet: Bool {
        viewModel.isReady && !showingSettings && !dismissingSettings && (showingScanner || showingOnlineFlow)
    }

    private var credentialsContent: some View {
        CredentialsTabView(viewModel: viewModel, selectedDetailsID: $selectedCredentialDetailsID, cards: credentialCards,
            onOpenSettings: openSettings, onOpenHistory: {
                guard let scope = viewModel.historyNavigationScope else { return }
                historyLocation.open(scope: scope)
                showingHistory = true
            }, historyFocusReturn: returnFocusToClock, onScan: { showingScanner = true }, onShareNearby: startNearbySharing,
            nearbyPreparing: nearbySheet.isPreparing, nearbyEnabled: !proximity.closing,
            statusNotices: canShowStatusNotice ? viewModel.walletStatusNotices : [])
            .accessibilityHidden(showingTaskSheet || nearbySheet.keepsHomeVisible)
    }

    private func closeHistory() {
        historyLocation.clear()
        showingHistory = false
    }

    private func returnHome() {
        showingScanner = false
        if viewModel.externalFlow != nil { viewModel.closeExternalFlow(); return }
        if viewModel.awaitingSigning { viewModel.declineOffer(); return }
        viewModel.startNewReceiveFlow()
        viewModel.startNewPresentationFlow()
        viewModel.proximityPresentation.dismiss()
        viewModel.selectedTab = .credentials
    }

    private func startNearbySharing() {
        if nearbySheet.isPreparing {
            proximity.requestClose()
            return
        }
        guard case .idle = nearbySheet, !proximity.active else { return }
        viewModel.startNewPresentationFlow()
        viewModel.selectedTab = .present
        nearbySheet = .preparing
        proximity.start()
        synchronizeNearbySheet()
    }

    private func synchronizeNearbySheet() {
        if proximity.active {
            switch nearbySheet {
            case .idle:
                nearbySheet = proximity.hasEntryContent ? .presented : .preparing
            case .preparing where proximity.hasEntryContent && !proximity.closing:
                nearbySheet = .presented
            case .hidden where !proximity.closing:
                // A rejected cancellation must restore the task and its actual SDK error.
                nearbySheet = .presented
            default: break
            }
        } else {
            switch nearbySheet {
            case .presented: nearbySheet = .dismissing
            case .preparing, .hidden: finishNearbyDismissal()
            default: break
            }
        }
    }

    private func dismissNearbySheet() {
        guard case .presented = nearbySheet else { return }
        guard !proximity.active || proximity.canClose else { return }
        // Visibility changes immediately, even while the SDK is still draining cleanup.
        nearbySheet = .dismissing
        if proximity.active { proximity.requestClose() }
    }

    private func nearbySheetDidDismiss() {
        if case .presented = nearbySheet { dismissNearbySheet() }
        guard case .dismissing = nearbySheet else { return }
        nearbySheet = .hidden
        synchronizeNearbySheet()
    }

    private func finishNearbyDismissal() {
        guard !proximity.active else { return }
        if viewModel.isReady && viewModel.externalFlow == nil && viewModel.presentationSharingReview == nil && !viewModel.presentationCompleted {
            viewModel.startNewPresentationFlow()
            viewModel.selectedTab = .credentials
        }
        proximity.finishDismissedPresentation()
        nearbySheet = .idle
    }

    private func openLink(_ value: String, kind: WalletLinkKind) {
        guard showingScanner, let url = URL(string: value) else { return }
        viewModel.openResolvedLink(url, kind: kind)
        showingScanner = false
    }

}

/// Native presentation and SDK cleanup complete independently; neither can reopen the other.
private enum NearbySheetPresentation {
    case idle
    case preparing
    case presented
    case dismissing
    case hidden

    var isPresented: Bool { if case .presented = self { return true }; return false }
    var isPreparing: Bool { if case .preparing = self { return true }; return false }
    var keepsHomeVisible: Bool { if case .idle = self { return false }; return true }

}

private struct NearbySheetSessionState: Equatable {
    let active: Bool
    let entryReady: Bool
    let closing: Bool
}

/// Keep wallet-opening status visible after the key operation succeeds.
private struct WalletSetupView: View {
    @State private var importing = false
    @State private var importSummary: String?
    @ObservedObject var viewModel: WalletViewModel
    @ObservedObject var model: WalletIdentityScreenModel

    var body: some View {
        if model.identity == nil {
            WalletIdentityView(biometricAvailability: viewModel.biometricSigningRecoveryAvailability,
                biometricKind: viewModel.access.biometricKind, model: model,
                importRow: WalletImportRow(summary: importSummary) { importing = true })
                .sheet(isPresented: $importing) {
                    NavigationView {
                        WalletMigrationView(viewModel: viewModel, onRestored: { importSummary = $0 })
                    }.navigationViewStyle(.stack)
                }
        } else {
            VStack(alignment: .leading, spacing: 16) {
                Text("Your signing key is ready").font(.title2)
                if viewModel.isLoading {
                    WalletProgressRow(String(localized: "Opening wallet…"))
                } else {
                    Text(viewModel.statusMessage).foregroundStyle(.secondary)
                    WalletActions(primary: WalletAction("Retry opening wallet", perform: viewModel.retryOpeningWallet))
                }
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            .navigationTitle("Set up your wallet")
            .navigationBarTitleDisplayMode(.inline)
        }
    }
}
