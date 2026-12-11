package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.proximity.ProximityAction
import id.walt.wallet2.mobile.proximity.ProximityActionResult
import id.walt.wallet2.mobile.proximity.ProximityDocumentSubmission
import id.walt.wallet2.mobile.proximity.ProximityElementReference
import id.walt.wallet2.mobile.proximity.ProximityHostActionResult
import id.walt.wallet2.mobile.proximity.ProximityRemediationAction
import id.walt.wallet2.mobile.proximity.ProximityReview
import id.walt.wallet2.mobile.proximity.ProximityApproval
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import id.walt.wallet2.mobile.proximity.ProximityPreparationResult
import id.walt.wallet2.mobile.proximity.ProximityReaderPolicy
import id.walt.wallet2.mobile.proximity.ProximitySession
import id.walt.wallet2.mobile.proximity.ProximitySharingPlan
import id.walt.wallet2.mobile.proximity.ProximityState
import id.walt.wallet2.mobile.proximity.ProximitySubmission
import id.walt.wallet2.mobile.proximity.ProximityUnsatisfiedRequest
import id.walt.wallet2.mobile.proximity.trust.ProximityConfiguredReaderTrustEvaluator
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlFetcher
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlRevocationEvaluator
import id.walt.wallet2.mobile.proximity.trust.ProximityCrlScope
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderRevocationPolicy
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustAnchor
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustConfiguration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Compiled examples checked against the public guide; never opens radios during tests. */
@Suppress("UNUSED_PARAMETER")
internal class ProximitySnippets {
    // doc-snippet:start kotlin-proximity-session
    suspend fun share(wallet: Wallet, configuration: ProximityConfiguration) {
        val capabilities = wallet.proximityPresentationCapabilities(configuration)
        showUnavailableMethods(capabilities)
        observe(wallet.startProximityPresentation(configuration))
    }

    suspend fun observe(session: ProximitySession) {
        try {
            session.state.first { state ->
                when (state) {
                    is ProximityState.CheckingPrerequisites -> showRemediation(session, state.capabilities)
                    is ProximityState.EngagementReady -> showEngagements(state.engagements)
                    is ProximityState.Connecting -> showEngagements(state.engagements)
                    is ProximityState.ReviewRequired -> showProximityReview(session, state.review)
                    is ProximityState.PreparationRequired -> showPreparationReview(state.plan, state.reason)
                    is ProximityState.AuthorizingHolderKey -> showHolderAuthorization(state.authorization)
                    is ProximityState.Completed -> showCompletion(state.exchanges, state.declined)
                    is ProximityState.NoData -> showNoData(state.exchange, state.unsatisfiedRequest)
                    is ProximityState.Failed -> showProximityError(state.error)
                    ProximityState.Cancelled -> showCancelled()
                    is ProximityState.Preparing,
                    is ProximityState.AwaitingRequest,
                    is ProximityState.SendingResponse,
                    is ProximityState.AwaitingNextRequest,
                    is ProximityState.Terminating -> showProximityProgress(state)
                }
                state is ProximityState.PreparationRequired || state is ProximityState.Completed ||
                    state is ProximityState.NoData || state is ProximityState.Failed ||
                    state is ProximityState.Cancelled
            }
        } finally {
            session.close()
            showDelivery(session.delivery)
        }
    }
    // doc-snippet:end kotlin-proximity-session

    // doc-snippet:start kotlin-proximity-decide
    suspend fun permissionResult(session: ProximitySession, granted: Boolean) {
        val outcome = if (granted) ProximityHostActionResult.Completed else ProximityHostActionResult.Failed
        handle(session.dispatch(ProximityAction.ReportRemediation(
            ProximityRemediationAction.RequestBluetoothPermission, outcome,
        )))
    }

    suspend fun decide(
        session: ProximitySession, displayed: ProximityReview,
        approved: Boolean, credentialId: String, shownRevision: String,
    ) {
        if (!approved) {
            handle(session.dispatch(ProximityAction.Decline(displayed.reviewId)))
            return
        }
        val age = ProximityElementReference("org.iso.18013.5.1", "age_over_18")
        val choice = ProximityDocumentSubmission(
            displayed.documents.single().requestIndex, credentialId, setOf(age),
        )
        val action = ProximityAction.Approve(displayed.reviewId, ProximitySubmission(listOf(choice)))
        handle(session.dispatchStatusReviewed(action, mapOf(credentialId to shownRevision)))
    }

    fun handle(result: ProximityActionResult) {
        when (result) {
            ProximityActionResult.Accepted -> Unit // Keep observing the session.
            is ProximityActionResult.Rejected -> showProximityError(result.error)
        }
    }
    // doc-snippet:end kotlin-proximity-decide

    // doc-snippet:start kotlin-proximity-reader
    fun restrictedSession(readerCA: String, fetcher: ProximityCrlFetcher): ProximityConfiguration {
        val status = ProximityCrlRevocationEvaluator(
            issuerCertificatesDerBase64Url = listOf(readerCA),
            scope = ProximityCrlScope.ValidatedPath,
            fetcher = fetcher,
        )
        val policy = ProximityReaderTrustConfiguration(
            trustAnchors = listOf(ProximityReaderTrustAnchor(readerCA)),
            revocationPolicy = ProximityReaderRevocationPolicy.Check(status),
        )
        return ProximityConfiguration(
            readerPolicy = ProximityReaderPolicy.RequireTrusted,
            readerTrustEvaluator = ProximityConfiguredReaderTrustEvaluator(policy),
        )
    }
    // doc-snippet:end kotlin-proximity-reader

    // doc-snippet:start kotlin-proximity-preparation
    suspend fun reconnect(
        wallet: Wallet, configuration: ProximityConfiguration,
        plan: ProximitySharingPlan, submission: ProximitySubmission,
        shownRevisions: Map<String, String>,
    ) {
        when (val result = plan.approveStatusReviewed(submission, shownRevisions)) {
            is ProximityPreparationResult.Rejected -> showProximityError(result.error)
            is ProximityPreparationResult.Prepared -> {
                val approval = result.sharing
                try {
                    val next = configuration.copy(approval = ProximityApproval.Prepared(approval))
                    observe(wallet.startProximityPresentation(next))
                } finally {
                    withContext(NonCancellable) { approval.revoke() }
                }
            }
        }
    }
    // doc-snippet:end kotlin-proximity-preparation

    private fun showRemediation(session: ProximitySession, value: Any) = Unit
    private fun showDelivery(value: Any) = Unit
    private fun showUnavailableMethods(value: Any) = Unit
    private fun showEngagements(value: Any) = Unit
    private fun showProximityReview(session: ProximitySession, value: Any) = Unit
    private fun showPreparationReview(plan: Any, reason: Any) = Unit
    private fun showHolderAuthorization(value: Any) = Unit
    private fun showCompletion(exchanges: Any, declined: Any) = Unit
    private fun showNoData(exchange: Any, request: ProximityUnsatisfiedRequest) = Unit
    private fun showProximityError(value: Any) = Unit
    private fun showCancelled() = Unit
    private fun showProximityProgress(value: Any) = Unit
}
