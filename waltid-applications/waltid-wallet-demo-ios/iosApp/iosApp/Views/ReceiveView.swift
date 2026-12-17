import SwiftUI
import WalletDemoSharingUI
import WalletSDK

struct ReceiveView: View {
    @ObservedObject var viewModel: WalletViewModel
    var onBack: (() -> Void)? = nil
    @Environment(\.openURL) private var openURL
    @Environment(\.walletSheetLayoutReady) private var sheetLayoutReady
    @Environment(\.scenePhase) private var scenePhase
    @FocusState private var transactionCodeFocused: Bool

    var body: some View {
        WalletNavigationContainer {
            Group {
                if case .unavailableCallback = viewModel.externalFlow {
                    Text("The original receiving session is no longer available. Check your wallet before starting again.")
                        .padding(20).accessibilityIdentifier("wallet.external.unavailable")
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                } else if let preview = viewModel.offerPreview {
                    reviewContent(preview: preview)
                } else if viewModel.issuanceReceipt != nil || !viewModel.deferredCredentials.isEmpty {
                    resultContent
                } else {
                    WalletRequestStatus(viewModel: viewModel, tab: .receive,
                        onRetry: viewModel.previewOffer, onClose: finishReceiving)
                }
            }
            .background(Color(.systemGroupedBackground))
            .navigationTitle(viewModel.offerPreview == nil && (viewModel.issuanceReceipt != nil || !viewModel.deferredCredentials.isEmpty)
                ? "Receiving result" : "Receive credentials")
            .navigationBarTitleDisplayMode(.inline)
            .walletFlowToolbar(onBack: onBack, backEnabled: viewModel.externalFlow != nil ? viewModel.canDismissExternalFlow : !viewModel.isLoading,
                external: viewModel.externalFlow != nil)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier(WalletAccessibilityID.receiveTabContent)
        }
        .walletDetailDismissal(perform: onBack,
            enabled: viewModel.externalFlow != nil ? viewModel.canDismissExternalFlow : !viewModel.isLoading,
            identifier: viewModel.externalFlow != nil ? "wallet.external.close" : "wallet.flowBack")
        .id(viewModel.receiveNavigationResetKey)
        .onChange(of: viewModel.authorizationRequestURL) { authorizationURL in
            guard let authorizationURL else { return }
            openURL(authorizationURL)
            viewModel.authorizationRequestOpened()
        }
    }

    @ViewBuilder
    private func reviewContent(preview: IssuanceOfferPreview) -> some View {
        let signingTargets = viewModel.signingTargets
        let content = offerContent(preview: preview, signingTargets: signingTargets)
        let actions = OfferReviewActions(
            requiresIssuerAuthentication: preview.grant == .authorizationCode,
            isAcceptEnabled: viewModel.acceptOfferEnabled,
            isReviewEnabled: viewModel.offerReviewEnabled,
            onAccept: viewModel.acceptOffer,
            onDecline: viewModel.declineOffer,
            awaitingSigning: viewModel.awaitingSigning
        )
        if preview.transactionCode != nil && signingTargets.isEmpty {
            ScrollViewReader { scroll in
                let revealCode = {
                    if transactionCodeFocused {
                        scroll.scrollTo(WalletAccessibilityID.offerTransactionCodeSection, anchor: .bottom)
                    }
                }
                VStack(spacing: 0) {
                    WalletReviewScaffold(showsActions: false) {
                        content
                    } actions: {
                        EmptyView()
                    }
                    .background {
                        GeometryReader { viewport in
                            Color.clear.onChange(of: viewport.size.height) { _ in revealCode() }
                        }
                    }
                    WalletFooter { actions }
                }
                .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardDidShowNotification)) { _ in revealCode() }
                .onChange(of: scenePhase) { phase in if phase == .active { revealCode() } }
            }
        } else {
            WalletReviewScaffold {
                content
            } actions: {
                actions
            }
        }
    }

    @ViewBuilder
    private func offerContent(preview: IssuanceOfferPreview, signingTargets: [IssuanceCredentialTarget]) -> some View {
        WalletTabStatusBanner(viewModel: viewModel, tab: .receive)
        OfferReviewView(
            preview: preview,
            isReviewEnabled: viewModel.offerReviewEnabled,
            selectionLocked: viewModel.selectionLocked,
            copies: viewModel.issuanceCopyCounts,
            onCopiesChange: viewModel.updateIssuanceCopies,
            txCode: viewModel.txCode,
            onTxCodeChange: viewModel.updateTxCode,
            transactionCodeFocus: $transactionCodeFocused,
            signingTargets: signingTargets
        )
        if let warning = viewModel.transactionDataProfilesWarning {
            WarningBannerView(message: warning)
        }
    }

    private var pendingCredentials: [DeferredCredential] {
        viewModel.deferredCredentials.filter { viewModel.issuanceReceipt?.pendingIDs.contains($0.id) ?? true }
    }

    private var resultContent: some View {
        WalletReviewScaffold {
            if viewModel.statusIsError(for: .receive) {
                WalletTabStatusBanner(viewModel: viewModel, tab: .receive)
            }
            if let receipt = viewModel.issuanceReceipt, !receipt.pendingIDs.isSubset(of: Set(pendingCredentials.map(\.id))) {
                Text("Save unconfirmed. Refresh status before starting another request.")
            }
            IssuanceResultContent(receipt: viewModel.issuanceReceipt, summaries: viewModel.receivedCredentials,
                credentialRevision: viewModel.credentialRevision, pending: pendingCredentials,
                busy: viewModel.isLoading, missingSavedCount: viewModel.missingReceivedCredentialIDs.count,
                loadCredential: viewModel.credential(id:), onResume: viewModel.resumeDeferredCredential)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier(sheetLayoutReady && !viewModel.isLoading
                    ? "issuance-receipt-ready" : "issuance-receipt")
        } actions: {
            WalletActions(primary: WalletAction("Done", enabled: !viewModel.isLoading, identifier: "issuance-done") {
                finishReceiving()
            }, secondary: pendingCredentials.isEmpty && viewModel.issuanceReceipt?.pendingIDs.isEmpty != false && !viewModel.receivedDetailsUnavailable ? nil : WalletAction("Refresh status",
                enabled: !viewModel.isLoading, identifier: "issuance-refresh", perform: viewModel.refreshIssuanceStatus))
        }
        .walletSuccessDismissal(key: viewModel.receiveNavigationResetKey,
            enabled: viewModel.receiveCompleted && !viewModel.isLoading && !viewModel.statusIsError(for: .receive)
                && viewModel.issuanceReceiptComplete && pendingCredentials.isEmpty
                && !viewModel.receivedCredentials.isEmpty, onDone: finishReceiving)
    }

    private func finishReceiving() {
        if viewModel.externalFlow != nil { viewModel.closeExternalFlow() }
        else { viewModel.selectedTab = .credentials }
    }
}
