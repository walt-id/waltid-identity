import SwiftUI
import WalletDemoSharingUI
import WalletSDK
import WalletDemoIdentityDocumentSupport

struct ProximityPresentationView: View {
    @Environment(\.credentialStatusUI) private var statusUI
    @StateObject private var submission = ReviewSubmissionGate<ReviewSubmissionBinding<NearbySubmissionKey>>()
    @ObservedObject var viewModel: ProximityPresentationViewModel
    @Binding var approvalMode: WalletDemoProximityApprovalMode
    var headerOwnsClose = false
    var onConnectionOptions: (() -> Void)? = nil
    var credentialSummaries: [CredentialSummary] = []
    let credentialDetailsByID: [String: CredentialDetails]

    var body: some View {
        Group {
            if viewModel.showsEngagement {
                presentationBody.padding(.horizontal).padding(.vertical, 8)
                    .safeAreaInset(edge: .bottom, spacing: 0) {
                        if showsActions { WalletFooter { actions } }
                    }
            } else {
                WalletReviewScaffold(showsActions: showsActions) {
                    presentationBody
                } actions: { actions }
            }
        }.environment(\.credentialStatusUI, statusUI.readOnly)
    }

    private var presentationBody: some View {
        Group {
            if viewModel.showsEngagement {
                ProximityEngagementContent(viewModel: viewModel, approvalMode: $approvalMode, credentialDetailsByID: credentialDetailsByID,
                    onConnectionOptions: onConnectionOptions)
            } else {
                VStack(alignment: .leading, spacing: 16) {
                    if viewModel.review != nil { ReviewChangedNotice(submission) }
                    if let onConnectionOptions {
                        WalletSection { WalletNavigationRow("Connection options", symbol: "network", action: onConnectionOptions)
                            .accessibilityIdentifier("proximity-connection-options") }
                    }
                    if let sharing = pendingPreparedSharing {
                        ProximityPreparedSharingSummary(sharing: sharing, credentialDetailsByID: credentialDetailsByID)
                    }
                    if viewModel.isTerminal && viewModel.deliveryUncertain {
                        ProximityTerminalContent(title: String(localized: "Delivery uncertain"),
                            message: String(localized: "The reader may have received this response. Check with the reader before sharing again."))
                    } else { content }
                    if earlierResponses == 1 {
                        Text("Your wallet sent 1 earlier response in this session.")
                    } else if earlierResponses > 1 {
                        Text("Your wallet sent \(earlierResponses) earlier responses in this session.")
                    }
                    if let route = viewModel.connectedRoute {
                        ProximityConnectionDetails(route: route)
                    }
                }
            }
        }
        .accessibilityIdentifier(WalletAccessibilityID.proximityScreen)
    }

    private var earlierResponses: Int {
        if case .completed(_, _, .some) = viewModel.sessionState { return viewModel.sentResponses - 1 }
        return viewModel.sentResponses
    }

    private var canCancel: Bool {
        !viewModel.closing && !viewModel.isTerminal && (viewModel.sessionState == nil || viewModel.sessionState?.legalActions.contains(.cancel) == true)
    }

    private var showsActions: Bool {
        (!headerOwnsClose && canCancel) || viewModel.review != nil || viewModel.isTerminal || viewModel.actionErrorMessage != nil
    }

    @ViewBuilder private var actions: some View {
            if let message = viewModel.actionErrorMessage {
                StatusBannerView(message: message, isLoading: false, isError: true)
            }
            if viewModel.preparingApproval && viewModel.recentPlan?.isExpired == true {
                WalletActions(
                    primary: WalletAction(String(localized: "Get a new request"),
                        identifier: WalletAccessibilityID.proximityApproveButton, perform: viewModel.restart),
                    secondary: headerOwnsClose ? nil : WalletAction(String(localized: "Cancel"), identifier: WalletAccessibilityID.proximityCancelButton,
                        perform: viewModel.requestClose)
                )
            } else if viewModel.review != nil {
                reviewActions
            } else if canCancel && !headerOwnsClose {
                WalletActions(secondary: WalletAction("Cancel", identifier: WalletAccessibilityID.proximityCancelButton,
                    perform: viewModel.requestClose))
            } else if viewModel.isTerminal {
                ProximityOutcomeActions(viewModel: viewModel)
            }
    }

    private var reviewActions: some View {
        let key = NearbySubmissionKey(review: viewModel.review, selections: viewModel.selections,
            continueAfterResponse: viewModel.continueAfterResponse, preparing: viewModel.preparingApproval)
        let reject: (() -> Void)? = viewModel.preparingApproval ? nil : { viewModel.decline() }
        return ReviewActions<NearbySubmissionKey>(
                    gate: submission,
                    selectionComplete: viewModel.canApprove && viewModel.selections.allSatisfy { credentialDetailsByID[$0.credentialID] != nil },
                    isLoading: viewModel.pendingReviewID != nil,
                    reviewKey: key,
                    credentialStatuses: selectedStatuses,
                    onSubmit: { revisions in
                        guard key == NearbySubmissionKey(review: viewModel.review, selections: viewModel.selections,
                            continueAfterResponse: viewModel.continueAfterResponse, preparing: viewModel.preparingApproval) else { return }
                        viewModel.approve(reviewedStatus: revisions)
                    },
                    onReject: reject,
                    onCancel: viewModel.requestClose,
                    presentation: .proximity, showCancelWithReject: !headerOwnsClose,
                    showCancel: !viewModel.preparingApproval || !headerOwnsClose,
                    submitTitleOverride: viewModel.preparingApproval ? String(localized: "Approve and get ready") : nil
                )
    }

    private var selectedStatuses: [ReviewCredentialStatus] {
        var seen = Set<String>()
        return viewModel.selections.filter { seen.insert($0.credentialID).inserted }.map { selection in
            let summary = credentialDetailsByID[selection.credentialID]?.cardSummary
            let option = viewModel.review?.documents.flatMap(\.credentialOptions).first { $0.credentialID == selection.credentialID }
            return ReviewCredentialStatus(credentialID: selection.credentialID,
                title: summary?.title ?? option?.label ?? String(localized: "Credential"),
                issuer: summary?.issuer ?? option?.issuer, context: statusUI)
        }
    }

    private var pendingPreparedSharing: ProximityPreparedSharing? {
        switch viewModel.sessionState {
        case .checkingPrerequisites, .preparing, .engagementReady, .connecting, .awaitingRequest:
            return viewModel.preparedSharing
        default: return nil
        }
    }

    @ViewBuilder
    private var content: some View {
        if viewModel.startupFailed {
            ProximityFailureContent(
                message: String(localized: "The in-person presentation could not be started")
            )
        } else if let state = viewModel.sessionState {
            switch state {
            case .checkingPrerequisites(let capabilities):
                if capabilities.mayStart && !capabilities.remediationActions.contains(.requestBluetoothPermission) {
                    ProximityProgressContent(message: String(localized: "Preparing a secure presentation…"))
                } else {
                    ProximityPrerequisiteContent(
                        capabilities: capabilities,
                        actionInProgress: viewModel.hostActionInProgress,
                        onRetry: viewModel.retryPrerequisites,
                        onContinueWithAvailableConnection: viewModel.continueWithAvailableConnection,
                        onRemediate: viewModel.remediate
                    )
                }
            case .preparing:
                ProximityProgressContent(message: String(localized: "Preparing a secure presentation…"))
            case .engagementReady:
                ProximityEngagementContent(viewModel: viewModel, approvalMode: $approvalMode, credentialDetailsByID: credentialDetailsByID,
                    onConnectionOptions: onConnectionOptions)
            case .connecting:
                ProximityProgressContent(message: String(localized: "Connecting to reader…"))
            case .awaitingRequest:
                ProximityProgressContent(
                    message: String(localized: "Connected. Waiting for the reader's request…")
                )
            case .reviewRequired(let review, let reason):
                if reason == .preparedSharingChanged {
                    Text("The reader or request has changed. Nothing was shared using your earlier approval. Review these new details.")
                        .foregroundStyle(.red)
                }
                ProximityReviewContent(
                    review: review,
                    selections: viewModel.selections,
                    credentialSummaries: credentialSummaries,
                    credentialDetailsByID: credentialDetailsByID,
                    onSelectCredential: viewModel.selectCredential,
                    onToggleElement: viewModel.toggleElement,
                    continueAfterResponse: viewModel.continueAfterResponse,
                    onContinueAfterResponseChange: viewModel.setContinueAfterResponse,
                    allowContinuation: true, enabled: viewModel.pendingReviewID == nil
                )
            case .preparationRequired(let plan, let reason):
                preparationContent(plan: plan, reason: reason)
            case .authorizingHolderKey:
                ProximityProgressContent(message: String(localized: "Confirming the selected credentials…"))
            case .sendingResponse:
                ProximityProgressContent(message: String(localized: "Sharing the approved data…"))
            case .awaitingNextRequest:
                ProximityProgressContent(
                    message: String(localized: "Response sent. Waiting for another request…")
                )
            case .terminating:
                ProximityProgressContent(message: String(localized: "Closing the secure connection…"))
            case .completed(_, let declined, let receipt):
                ProximityTerminalContent(
                    title: declined
                        ? String(localized: "Request declined")
                        : String(localized: "Presentation complete"),
                    message: declined
                        ? String(localized: "No credential data was shared for this request.")
                        : String(localized: "The approved credential data was sent to the reader."),
                    receipt: receipt, credentialDetailsByID: credentialDetailsByID
                )
                .walletSuccessDismissal(key: 0,
                    enabled: !declined && receipt != nil && earlierResponses <= 0 && !viewModel.deliveryUncertain
                        && viewModel.actionErrorMessage == nil
                        && viewModel.hostActionInProgress == nil, onDone: viewModel.requestClose)
            case .noData(_, let request):
                VStack(alignment: .leading, spacing: 16) {
                    ProximityTerminalContent(
                        title: String(localized: "Request could not be satisfied"),
                        message: String(localized: "No credential data was shared for this request.")
                    )
                    ProximityUnsatisfiedRequestContent(request: request)
                }
            case .cancelled:
                ProximityTerminalContent(
                    title: String(localized: "Presentation cancelled"),
                    message: String(localized: "The nearby presentation was closed.")
                )
            case .failed(let error):
                ProximityFailureContent(message: error.message)
            }
        } else {
            ProximityProgressContent(message: String(localized: "Checking this device…"))
        }
    }

    @ViewBuilder
    private func preparationContent(plan: ProximitySharingPlan, reason: ProximityReviewReason) -> some View {
        Text("Review before reconnecting").font(.title2.bold()).accessibilityAddTraits(.isHeader)
        Text("No data has been shared. Choose what to share with this reader, then approve once before reconnecting.")
        if reason == .preparedSharingChanged {
            Text("The reader or request has changed. Your earlier approval was not used.").foregroundStyle(.red)
        }
        ProximityReviewContent(
            review: plan.review,
            selections: viewModel.selections,
            credentialSummaries: credentialSummaries,
            credentialDetailsByID: credentialDetailsByID,
            onSelectCredential: viewModel.selectCredential,
            onToggleElement: viewModel.toggleElement,
            continueAfterResponse: false,
            onContinueAfterResponseChange: viewModel.setContinueAfterResponse,
            allowContinuation: false, enabled: viewModel.pendingReviewID == nil
        )
        MetadataDisclosure(title: "Reader certificate identity", initiallyExpanded: false) {
            Text(plan.readerCertificateSHA256).font(.caption).textSelection(.enabled)
        }
    }

}

private struct NearbySubmissionKey: Equatable {
    let review: ProximityReview?
    let selections: [ProximityDocumentSelection]
    let continueAfterResponse: Bool
    let preparing: Bool
}
