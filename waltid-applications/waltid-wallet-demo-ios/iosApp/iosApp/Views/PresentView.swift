import SwiftUI
import WalletDemoSharingUI
import WebKit
import WalletSDK

enum ProximityPresentationLifecyclePolicy {
    static func shouldInterrupt(for phase: ScenePhase) -> Bool {
        phase == .background
    }
}

struct PresentView: View {
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase
    @ObservedObject var viewModel: WalletViewModel
    let onBack: (() -> Void)?
    let nearbySheet: Bool
    @ObservedObject private var proximityPresentation: ProximityPresentationViewModel
    @StateObject private var proximityScreenPolicy = ProximityScreenPolicy()
    @State private var showingConnectionOptions = false
    @State private var showingHistory = false
    @State private var credentialDetailsByID: [String: CredentialDetails] = [:]
    @State private var detailsKey: ProximityDetailsKey?
    @State private var renderedSharingOptions: [PresentationCredentialOption] = []
    @StateObject private var submission = ReviewSubmissionGate<ReviewSubmissionBinding<OnlineSubmissionKey>>()

    init(viewModel: WalletViewModel, onBack: (() -> Void)? = nil, nearbySheet: Bool = false) {
        self.onBack = onBack
        self.nearbySheet = nearbySheet
        _viewModel = ObservedObject(wrappedValue: viewModel)
        _proximityPresentation = ObservedObject(wrappedValue: viewModel.proximityPresentation)
    }

    var body: some View {
        WalletNavigationContainer {
            Group {
                if nearbySheet { proximityContent }
                else if viewModel.presentationCompleted { resultContent }
                else if let review = viewModel.presentationSharingReview {
                    onlineReviewContent(review: review)
                } else if proximityPresentation.active {
                    proximityContent
                } else if viewModel.pendingPresentationContinuationURL != nil || viewModel.pendingPresentationFormPostHTML != nil {
                    WalletReviewScaffold(showsActions: false) { WalletProgressRow("Finishing the response…") } actions: {}
                } else {
                    WalletRequestStatus(viewModel: viewModel, tab: .present,
                        onRetry: viewModel.previewPresentation, onClose: closeReview)
                }
            }
            .navigationTitle(nearbySheet || proximityPresentation.active ? "Share nearby" : viewModel.presentationCompleted ? "Sharing result" : "Share credentials")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if requestHistoryID != nil && !viewModel.presentationCompleted && !nearbySheet {
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Button { showingHistory = true } label: {
                            Label("Report this request", systemImage: "flag")
                        }.accessibilityLabel("Report this request")
                    }
                }
            }
            .sheet(isPresented: $showingHistory) {
                if let id = requestHistoryID {
                    ActiveRequestHistory(viewModel: viewModel, id: id, close: { showingHistory = false })
                }
            }
            .walletDetailDestination(isPresented: $showingConnectionOptions) {
                ConnectionSettingsView(viewModel: viewModel)
                    .walletFlowToolbar(onBack: proximityPresentation.requestClose, backEnabled: proximityPresentation.canClose,
                        closing: proximityPresentation.closing || !proximityPresentation.active)
            }
            .walletFlowToolbar(onBack: nearbySheet || proximityPresentation.active ? proximityPresentation.requestClose : onBack,
                backEnabled: nearbySheet || proximityPresentation.active ? proximityPresentation.canClose : viewModel.externalFlow != nil ? viewModel.canDismissExternalFlow : !viewModel.isLoading,
                external: viewModel.externalFlow != nil,
                closing: proximityPresentation.closing || nearbySheet && !proximityPresentation.active,
                closeLabel: viewModel.presentationSharingReview?.request.responseDestination != nil || viewModel.presentationError != nil
                    ? "Close without replying" : "Close request")
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier(WalletAccessibilityID.presentTabContent)
        }
        .walletDetailDismissal(perform: nearbySheet || proximityPresentation.active ? proximityPresentation.requestClose : onBack,
            enabled: nearbySheet || proximityPresentation.active ? proximityPresentation.canClose : viewModel.externalFlow != nil ? viewModel.canDismissExternalFlow : !viewModel.isLoading,
            identifier: viewModel.externalFlow != nil ? "wallet.external.close" : "wallet.flowBack")
        .id(viewModel.presentationNavigationResetKey)
        .onChange(of: viewModel.pendingPresentationContinuationURL) { url in
            guard let url else { return }
            if let deadline = viewModel.presentationDeliveryDeadline, Date() >= deadline {
                viewModel.failPresentationContinuation("The presentation expired. Request a new presentation.")
                return
            }
            openURL(url) { accepted in
                if accepted {
                    viewModel.completePresentationContinuation()
                } else {
                    viewModel.failPresentationContinuation("No application can open the verifier response")
                }
            }
        }
        .background {
            if let html = viewModel.pendingPresentationFormPostHTML {
                PresentationFormPostWebView(
                    html: html,
                    deadline: viewModel.presentationDeliveryDeadline,
                    onCompleted: viewModel.completePresentationContinuation,
                    onFailed: viewModel.failPresentationContinuation
                )
                .frame(width: 1, height: 1)
                .opacity(0.01)
                .accessibilityHidden(true)
            }
        }
        .task(id: ProximityDetailsKey(review: proximityPresentation.displayedReview?.reviewID, ids: proximityCredentialIDs)) { await refreshProximityCredentialDetails() }
        .onAppear(perform: updateProximityScreenPolicy)
        .onDisappear { proximityScreenPolicy.restore() }
        .onChange(of: proximityPresentation.displayedEngagement == .qr) { _ in
            updateProximityScreenPolicy()
        }
        .onChange(of: proximityPresentation.canChangeConnectionOptions) { allowed in
            if !allowed && proximityPresentation.active && !proximityPresentation.closing { showingConnectionOptions = false }
        }
        .onChange(of: proximityPresentation.active) { _ in
            updateProximityScreenPolicy()
        }
        .onChange(of: proximityPresentation.isTerminal) { _ in
            updateProximityScreenPolicy()
        }
        .onChange(of: proximityPresentation.preparingApproval) { _ in
            updateProximityScreenPolicy()
        }
        .onChange(of: viewModel.selectedTab) { selectedTab in
            updateProximityScreenPolicy()
            if selectedTab != .present && proximityPresentation.active {
                proximityPresentation.cancel()
            }
        }
        .onChange(of: scenePhase) { phase in
            updateProximityScreenPolicy()
            if ProximityPresentationLifecyclePolicy.shouldInterrupt(for: phase) {
                proximityPresentation.handleLifecycleInterruption()
            }
        }
    }

    private var requestHistoryID: String? {
        (viewModel.presentationPreview?.previewHandle ?? viewModel.presentationError?.previewHandle)?.historyEntryID
    }

    private var proximityCredentialIDs: Set<String> {
        nearbySheet || proximityPresentation.active ? proximityPresentation.displayedCredentialIDs : []
    }

    private func refreshProximityCredentialDetails() async {
        let ids = proximityCredentialIDs
        credentialDetailsByID = [:]
        detailsKey = nil
        guard let review = proximityPresentation.displayedReview else { return }
        let result = await loadProximityCredentialDetails(review: review, for: ids, read: viewModel.credential(id:))
        guard !Task.isCancelled else { return }
        credentialDetailsByID = result
        detailsKey = ProximityDetailsKey(review: review.reviewID, ids: ids)
    }

    private func updateProximityScreenPolicy() {
        let foreground = scenePhase == .active
        let qrVisible = foreground && viewModel.selectedTab == .present
            && proximityPresentation.displayedEngagement == .qr
        proximityScreenPolicy.update(
            active: foreground && proximityPresentation.active && (!proximityPresentation.isTerminal || proximityPresentation.preparingApproval),
            qrVisible: qrVisible
        )
    }

    private func closeReview() {
        if let onBack { onBack() }
        else { viewModel.cancelPresentationReview(); viewModel.selectedTab = .credentials }
    }

    private var resultContent: some View {
        WalletReviewScaffold {
            Text(viewModel.statusMessage(for: .present)).font(.body)
                .foregroundStyle(viewModel.statusIsError(for: .present) ? Color.red : Color.primary)
        } actions: {
            WalletActions(primary: WalletAction("Done", identifier: "wallet.presentationDone", perform: closeReview))
        }.accessibilityIdentifier("wallet.presentationResult")
            .walletSuccessDismissal(key: viewModel.presentationNavigationResetKey,
                enabled: !viewModel.isLoading && !viewModel.statusIsError(for: .present), onDone: closeReview)
    }

    private func onlineReviewContent(review: SharingReviewModel) -> some View {
        let informationReady = renderedSharingOptions == review.credentialOptions
        let reviewedSelection = viewModel.presentationSharingSelection
        let reviewedPayment = viewModel.paymentReview
        let reviewedClaims = viewModel.claimReview
        let context = viewModel.credentialStatusUIContext
        let handle = viewModel.presentationPreview?.previewHandle
        let reject: () -> Void = {
            if let handle { viewModel.rejectPresentation(handle) }
        }
        let navigationKey = viewModel.presentationNavigationResetKey
        let refresh = viewModel.presentationStatusRefresh
        var reviewStatusUI = context
        let renderedReview = viewModel.retainedPresentationReview
        if let retained = renderedReview {
            reviewStatusUI.values = Dictionary(uniqueKeysWithValues: retained.statuses.map { ($0.credentialID, $0.value) })
        }
        reviewStatusUI.check = handle.map { handle in { id in
            guard submission.canRefresh, viewModel.presentationReviewEnabled else { return }
            viewModel.checkPresentationCredentialStatus(id, handle: handle, navigationKey: navigationKey)
        } }
        reviewStatusUI.checking = context.checking || refresh != nil || !submission.canRefresh || !viewModel.presentationReviewEnabled
        if let refresh, refresh.phase == .checking { reviewStatusUI.refreshing.insert(refresh.credentialID) }
        let submit: ([String: String]) -> Void = { _ in
            guard informationReady, renderedReview === viewModel.retainedPresentationReview,
                  review == viewModel.presentationSharingReview,
                  reviewedSelection == viewModel.presentationSharingSelection,
                  reviewedPayment == viewModel.paymentReview,
                  reviewedClaims == viewModel.claimReview,
                  context.contextKey == viewModel.credentialStatusUIContext.contextKey else { return }
            viewModel.submitPresentation()
        }
        return WalletReviewScaffold(showsActions: true) {
            ReviewChangedNotice(submission)
            WalletTabStatusBanner(viewModel: viewModel, tab: .present)
            if let statusError = viewModel.credentialStatusError { Text(statusError).font(.footnote).foregroundStyle(.red) }
            if let warning = viewModel.transactionDataProfilesWarning {
                WarningBannerView(message: warning)
            }

            SharingReviewView(
                review: review,
                selection: viewModel.presentationSharingSelection,
                selectionComplete: informationReady && viewModel.presentationCredentialSelectionComplete && viewModel.claimReview.canConfirm,
                isLoading: !viewModel.presentationReviewEnabled,
                isReadOnly: false,
                onToggleCredential: viewModel.togglePresentationCredential,
                onToggleDisclosure: viewModel.togglePresentationDisclosure,
                onSubmit: submit,
                onReject: reject,
                onCancel: closeReview,
                compact: false,
                showActions: false,
                paymentReview: viewModel.paymentReview,
                claimReview: viewModel.claimReview,
                onRetryClaimReview: viewModel.retryPresentationClaimReview,
                requestIdentity: viewModel.presentationNavigationResetKey
            )
        } actions: {
            ReviewActions(
                gate: submission,
                selectionComplete: informationReady && viewModel.claimReview.canConfirm && viewModel.presentationCredentialSelectionComplete && refresh == nil,
                isLoading: !viewModel.presentationReviewEnabled,
                reviewKey: OnlineSubmissionKey(handle: viewModel.presentationPreview?.previewHandle,
                    review: review, selection: reviewedSelection, claimReview: reviewedClaims),
                credentialStatuses: reviewStatusUI.selectedStatuses(review: review, selection: reviewedSelection),
                onSubmit: submit,
                onReject: reject,
                onCancel: closeReview,
                paymentReview: viewModel.paymentReview,
                isPayment: review.request.hasPaymentTransaction,
                unsignedStatusPaymentAction: review.request.unsignedStatusPaymentAction(payment: viewModel.paymentReview, claimReview: reviewedClaims),
                showCancelWithReject: false
            )
        }
        .environment(\.credentialStatusUI, reviewStatusUI)
        .onPreferenceChange(SharingReviewReadinessKey.self) { renderedSharingOptions = $0 }
        .onChange(of: refresh) { result in
            if let result, result.phase == .awaitingRender { viewModel.presentationStatusRefreshRendered(result.id) }
        }
        .onAppear {
            if let refresh, refresh.phase == .awaitingRender { viewModel.presentationStatusRefreshRendered(refresh.id) }
        }
        .onDisappear {
            if let handle { viewModel.releasePresentationStatusRefresh(handle: handle, navigationKey: navigationKey) }
        }
    }

    @ViewBuilder private var proximityContent: some View {
        let key = ProximityDetailsKey(review: proximityPresentation.displayedReview?.reviewID, ids: proximityCredentialIDs)
        if detailsKey == key && credentialDetailsByID.count != key.ids.count {
            WarningBannerView(message: String(localized: "Credential details unavailable"))
        }
        ProximityPresentationView(viewModel: proximityPresentation, approvalMode: $viewModel.proximityApprovalMode,
            headerOwnsClose: true,
            onConnectionOptions: proximityPresentation.showsConnectionOptions
                ? { showingConnectionOptions = true } : nil,
            credentialSummaries: viewModel.credentials, credentialDetailsByID: detailsKey == key ? credentialDetailsByID : [:])
            .id(proximityPresentation.review?.reviewID)
            .disabled(proximityPresentation.closing || !proximityPresentation.active)
            .allowsHitTesting(proximityPresentation.active && !proximityPresentation.closing)
    }

}

private struct OnlineSubmissionKey: Equatable {
    let handle: PresentationPreviewHandle?
    let review: SharingReviewModel
    let selection: SharingSelection
    let claimReview: ClaimReviewState
}

private struct PresentationFormPostWebView: UIViewRepresentable {
    let html: String
    let deadline: Date?
    let onCompleted: () -> Void
    let onFailed: (String) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onCompleted: onCompleted, onFailed: onFailed)
    }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        let webView = WKWebView(frame: .zero, configuration: configuration)
        if let deadline, Date() >= deadline {
            Task { @MainActor in onFailed("The presentation expired. Request a new presentation.") }
            return webView
        }
        webView.navigationDelegate = context.coordinator
        webView.loadHTMLString(html, baseURL: nil)
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {}

    static func dismantleUIView(_ webView: WKWebView, coordinator: Coordinator) {
        webView.stopLoading()
        webView.navigationDelegate = nil
    }

    final class Coordinator: NSObject, WKNavigationDelegate {
        private let onCompleted: () -> Void
        private let onFailed: (String) -> Void
        private var submittedNavigation: WKNavigation?
        private var finished = false

        init(onCompleted: @escaping () -> Void, onFailed: @escaping (String) -> Void) {
            self.onCompleted = onCompleted
            self.onFailed = onFailed
        }

        func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
            if let url = webView.url,
               url.absoluteString != "about:blank",
               url.scheme != "data" {
                submittedNavigation = navigation
            }
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            guard let submittedNavigation, submittedNavigation === navigation, !finished else { return }
            finished = true
            onCompleted()
        }

        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            fail(error)
        }

        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            guard (error as NSError).code != NSURLErrorCancelled else { return }
            fail(error)
        }

        private func fail(_ error: Error) {
            guard !finished else { return }
            finished = true
            onFailed(error.localizedDescription)
        }
    }
}

private struct ProximityDetailsKey: Equatable {
    let review: ProximityReviewID?
    let ids: Set<String>
}

@MainActor
func loadProximityCredentialDetails(
    review: ProximityReview, for ids: Set<String>, read: (String) async throws -> Credential?
) async -> [String: CredentialDetails] {
    var result: [String: CredentialDetails] = [:]
    for id in ids {
        guard !Task.isCancelled else { break }
        guard let claims = review.issuerClaimsJSON[id],
              let option = review.documents.lazy.flatMap({ $0.credentialOptions }).first(where: { $0.credentialID == id }) else { continue }
        let stored = try? await read(id)
        result[id] = await CredentialDisplayNormalizer.loadDetails(for: Credential(
            id: id, format: "mso_mdoc", credentialDataJSON: claims, issuer: option.issuer, label: option.label,
            metadataJSON: stored?.metadataJSON
        ))
    }
    return result
}
