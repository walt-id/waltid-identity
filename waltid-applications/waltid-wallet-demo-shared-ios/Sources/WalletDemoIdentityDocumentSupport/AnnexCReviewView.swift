import SwiftUI
import WalletDemoSharingUI
import WalletSDK

/// Hosts the wallet's shared sharing review for one Annex C presentation, in either demo's provider
/// extension.
///
/// This view is the whole provider UI: it owns the Apple request context and the two-stage
/// submission through ``AnnexCPresentationModel``, and renders the same review the in-app OpenID4VP
/// flow renders. Nothing here formats claims, names the requester or describes reader trust - all of
/// that is the shared review's job, so the two demos and the two transports cannot diverge on what a
/// request is saying.
@available(iOS 26.0, *)
public struct AnnexCReviewView: View {
    @StateObject private var model: AnnexCPresentationModel
    private let showDcApiPresentationPreview: Bool

    /// Creates the review UI over a prepared presentation model.
    public init(
        model: AnnexCPresentationModel,
        showDcApiPresentationPreview: Bool = true
    ) {
        _model = StateObject(wrappedValue: model)
        self.showDcApiPresentationPreview = showDcApiPresentationPreview
    }

    /// Creates the review UI for one Apple request context.
    ///
    /// - Parameters:
    ///   - context: Apple's request context.
    ///   - showDcApiPresentationPreview: When `false`, the holder still authorizes this request,
    ///     while the provider skips credential status checks until a failed direct submission.
    ///   - namespace: App Group, Keychain group and entitled document types shared with the host.
    public init(
        context: any AnnexCRequestContext,
        showDcApiPresentationPreview: Bool,
        namespace: IdentityDocumentNamespace
    ) {
        self.init(
            model: AnnexCPresentationModel(
                context: context,
                supportedDocumentTypes: namespace.supportedDocumentTypes,
                projection: {
                    DigitalCredentialRegistrationStorage.desiredRegistrations(appGroupIdentifier: namespace.appGroupIdentifier)
                },
                makeWallet: { try await namespace.providerWallet(walletID: $0) }
            ),
            showDcApiPresentationPreview: showDcApiPresentationPreview
        )
    }

    public var body: some View {
        let renderedSelection = model.selection
        let renderedReview = model.review
        let notices = [model.directSubmissionFailure, model.statusReviewNotice].compactMap { $0 }
        SharingReviewScreen(
            title: "Share documents",
            requestIdentity: ObjectIdentifier(model),
            review: model.review,
            selection: model.selection,
            selectionComplete: model.hasCompleteSelection,
            reviewsCredentialStatus: showDcApiPresentationPreview || model.directSubmissionFailure != nil,
            failure: model.failure,
            isSubmitting: model.isSubmitting,
            onToggleCredential: model.toggleCredential,
            onToggleDisclosure: model.toggleDisclosure,
            onSubmit: { revisions in
                Task {
                    guard renderedSelection == model.selection, renderedReview == model.review else { return }
                    await model.submit(reviewedStatus: revisions)
                }
            },
            // No Reject action: IdentityDocumentServices has no way to tell the reader it was
            // refused, so cancelling is the only truthful decline. Offering both would promise the
            // requester learns something it never learns.
            onReject: nil,
            onCancel: model.cancel,
            statusNotice: notices.isEmpty ? nil : notices.joined(separator: "\n")
        )
        .environment(\.credentialStatusUI, model.credentialStatusUIContext)
        .task {
            await model.prepare(reviewStatus: showDcApiPresentationPreview)
        }
    }
}
