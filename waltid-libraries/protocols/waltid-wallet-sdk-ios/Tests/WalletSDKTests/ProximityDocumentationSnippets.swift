import Foundation
import WalletSDK

/// Compiled examples checked against the public guides; not executed against radios.
@available(macOS 10.15, *)
@MainActor
private final class ProximityDocumentationSnippets {
    // doc-snippet:start swift-proximity-session
    func share(wallet: Wallet, configuration: ProximityConfiguration) async throws {
        let capabilities = try await wallet.proximityPresentationCapabilities(
            configuration: configuration
        )
        showUnavailableMethods(capabilities)
        let session = try await wallet.startProximityPresentation(configuration: configuration)
        try await observe(session)
    }

    func observe(_ session: ProximitySession) async throws {
        for await state in session.states {
            switch state {
            case .checkingPrerequisites(let current):
                showRemediation(session, current)
            case .engagementReady(let engagements), .connecting(let engagements):
                showEngagements(engagements)
            case .reviewRequired(let review, _):
                showReview(session, review)
            case .preparationRequired(let plan, let reason):
                showPreparationReview(plan, reason: reason)
            case .authorizingHolderKey(let authorization):
                showHolderAuthorization(authorization)
            case .completed(let exchanges, let declined, _):
                showCompletion(exchanges: exchanges, declined: declined)
            case .noData(let exchange, let request):
                showNoData(exchange: exchange, request: request)
            case .failed(let error):
                showFailure(error)
            case .cancelled:
                showCancelled()
            case .preparing, .awaitingRequest, .sendingResponse, .awaitingNextRequest, .terminating:
                showProgress(state)
            }
        }
        await session.close()
        showDelivery(try session.delivery)
    }
    // doc-snippet:end swift-proximity-session

    // doc-snippet:start swift-proximity-decide
    func permissionResult(_ session: ProximitySession, granted: Bool) async throws {
        let result = try await session.dispatch(
            .reportRemediation(.requestBluetoothPermission, granted ? .completed : .failed)
        )
        handle(result)
    }

    func decide(
        _ session: ProximitySession, displayed: ProximityReview,
        approved: Bool, credentialID: String, shownRevision: String
    ) async throws {
        if !approved {
            handle(try await session.dispatch(.decline(reviewID: displayed.reviewID)))
            return
        }
        guard displayed.documents.count == 1, let document = displayed.documents.first else { return }
        let age = try ProximityElementReference(namespace: "org.iso.18013.5.1", elementIdentifier: "age_over_18")
        let choice = try ProximityDocumentSubmission(
            requestIndex: document.requestIndex, credentialID: credentialID, disclosedElements: [age]
        )
        let submission = try ProximitySubmission(documents: [choice])
        handle(try await session.dispatchStatusReviewed(
            .approve(reviewID: displayed.reviewID, submission: submission),
            reviewedStatus: [credentialID: shownRevision]
        ))
    }

    func handle(_ result: ProximityActionResult) {
        switch result {
        case .accepted: break // Keep observing the session.
        case .rejected(let error): showFailure(error)
        }
    }
    // doc-snippet:end swift-proximity-decide

    #if os(iOS)
    // doc-snippet:start swift-proximity-reader
    func restrictedSession(
        readerCA: Data, fetcher: any ProximityCRLFetcher
    ) throws -> ProximityConfiguration {
        let status = try ProximityCRLRevocationEvaluator(
            issuerCertificatesDER: [readerCA],
            scope: .validatedPath,
            fetcher: fetcher
        )
        let policy = try ProximityReaderTrustConfiguration(
            trustAnchors: [ProximityReaderTrustAnchor(certificateDER: readerCA)],
            revocationPolicy: .check(status)
        )
        return try ProximityConfiguration(
            readerPolicy: .requireTrusted,
            readerTrustEvaluator: ProximityConfiguredReaderTrustEvaluator(configuration: policy)
        )
    }
    // doc-snippet:end swift-proximity-reader
    #endif

    // doc-snippet:start swift-proximity-preparation
    func reconnect(
        wallet: Wallet, configuration: ProximityConfiguration,
        plan: ProximitySharingPlan, submission: ProximitySubmission,
        shownRevisions: [String: String]
    ) async throws {
        switch try plan.approveStatusReviewed(submission, reviewedStatus: shownRevisions) {
        case .rejected(let error):
            showFailure(error)
        case .prepared(let approval):
            do {
                let next = configuration.withApproval(.prepared(approval))
                let session = try await wallet.startProximityPresentation(configuration: next)
                try await observe(session)
            } catch {
                await approval.revoke()
                throw error
            }
            await approval.revoke()
        }
    }
    // doc-snippet:end swift-proximity-preparation

    private func showRemediation(_ session: ProximitySession, _ value: Any) {}
    private func showDelivery(_ value: Any) {}
    private func showUnavailableMethods(_ value: Any) {}
    private func showEngagements(_ value: Any) {}
    private func showReview(_ session: ProximitySession, _ value: Any) {}
    private func showPreparationReview(_ plan: Any, reason: Any) {}
    private func showHolderAuthorization(_ value: ProximityHolderAuthorization) {}
    private func showCompletion(exchanges: Int, declined: Bool) {}
    private func showCancelled() {}
    private func showNoData(exchange: Any, request: ProximityUnsatisfiedRequest) {}
    private func showFailure(_ value: Any) {}
    private func showProgress(_ value: Any) {}
}
