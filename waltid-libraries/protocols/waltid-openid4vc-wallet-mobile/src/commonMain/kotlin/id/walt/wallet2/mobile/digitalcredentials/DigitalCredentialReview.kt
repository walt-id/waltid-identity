package id.walt.wallet2.mobile.digitalcredentials

import id.walt.wallet2.handlers.RetainedPresentationReview
import id.walt.wallet2.handlers.SubmitDcApiPresentationRequest
import id.walt.wallet2.mobile.presentation.ReviewedPresentationClaims
import id.walt.wallet2.mobile.presentation.ReviewedTransaction
import id.walt.wallet2.mobile.presentation.TransactionDataProfile
import id.walt.wallet2.mobile.presentation.reviewedTransactions
import id.walt.wallet2.mobile.presentation.toReviewedPresentationClaims
import id.walt.wallet2.status.WalletCredentialStatus

/**
 * One disclosure for a Digital Credentials API request. Keep the verified origin visible during
 * app review. Submit this same object once the holder has approved it. A new review supersedes it.
 */
public class DigitalCredentialReview internal constructor(
    internal val requestId: String,
    internal val retained: RetainedPresentationReview<SubmitDcApiPresentationRequest>,
    profiles: List<TransactionDataProfile>,
) {
    /** Exact claims and any additional Self-Issued ID Token identity the verifier will receive. */
    public val claims: ReviewedPresentationClaims = retained.claims.toReviewedPresentationClaims()

    /** Cached status advisories for the selected credentials. Review does not refresh them. */
    public val statuses: List<WalletCredentialStatus> get() = retained.status.credentials

    /** Every transaction in request order. Show its selected credential, details and any payment warnings. */
    public val transactions: List<ReviewedTransaction> = retained.reviewedTransactions(profiles)

    /**
     * When true, show the disclosure and obtain a decision in the app. When false, the app may
     * rely on a trusted picker that lets the holder inspect the origin and the exact selected values.
     * Android may put values behind View details. The wallet cannot tell whether the holder opened
     * it. Keep app review enabled if the holder must see every value before sharing.
     * This shortcut requires a matching registration version, one unambiguous set of simple mdoc
     * fields, and no additional identity, transaction or status warning. Apps can always ask again.
     */
    public val requiresAppReview: Boolean get() = retained.requiresAppReview
}
