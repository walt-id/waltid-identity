package id.walt.wallet2.mobile.presentation

import id.walt.verifier.openid.transactiondata.Ts12Payment
import id.walt.wallet2.consent.PreparedPaymentConsent
import id.walt.wallet2.handlers.RetainedPresentationReview
import id.walt.wallet2.handlers.SubmitPresentationRequest
import id.walt.wallet2.status.WalletCredentialStatus

/** Wallet-issued remote presentation review. Show the claims, additional identity, advisories and every transaction before submission. */
public class PresentationReview internal constructor(
    internal val retained: RetainedPresentationReview<SubmitPresentationRequest>,
    profiles: List<TransactionDataProfile>,
) {
    /** Effective disclosures, including any additional data the credential format carries. */
    public val claims: ReviewedPresentationClaims = retained.claims.toReviewedPresentationClaims()
    /** Local status of each selected credential at review time. */
    public val statuses: List<WalletCredentialStatus> get() = retained.status.credentials
    /** All transactions in request order, each with its selected authorizing credential. */
    public val transactions: List<ReviewedTransaction> = retained.reviewedTransactions(profiles)
}

/** One validated transaction. The wallet hashes the originally received base64url string for its proof. */
public class ReviewedTransaction internal constructor(
    /** Exact registered type. Use this to select the renderer for custom details. */
    public val type: String,
    /** Wallet-configured title. Prefer authenticated payment instructions when present. */
    public val displayName: String,
    /** The one option authorizing this item. Match both IDs to the credential shown to the holder. */
    public val authorizer: PresentationCredentialSelection,
    /**
     * Validated type-specific fields. Show every custom detail, preserving exact numeric values.
     * For issuer-directed payments use [payment][ReviewedTransaction.payment] and its field placements instead.
     */
    public val detailsJson: String,
    /**
     * Authenticated SD-JWT payment consent. Use its localized fields, placements and actions.
     * Omitted values remain signed. The recipient can verify the Key Binding JWT and its payment
     * hashes. Its authentication methods identify possession and inherence without a modality.
     */
    public val payment: PreparedPaymentConsent?,
    /** Show a wallet-owned warning and request separate confirmation before approving this unsigned payment. */
    public val requiresUnsignedRequestWarning: Boolean,
) {
    /**
     * Show wallet labels and all terms. The recipient can check the device signature, issuer
     * authorization and payment hash. The biometric check stays local. No SD-JWT issuer display
     * metadata or authentication-method claim applies to this payment.
     */
    public val isMdocPayment: Boolean get() = type == Ts12Payment.TYPE && payment == null
}

internal fun RetainedPresentationReview<*>.reviewedTransactions(
    profiles: List<TransactionDataProfile>,
): List<ReviewedTransaction> = buildList {
    for (item in transactions) add(ReviewedTransaction(
        item.type, profiles.single { it.type == item.type }.displayName,
        PresentationCredentialSelection(item.authorizer.queryId, item.authorizer.credentialId),
        item.detailsJson, payment.takeIf { item.type == Ts12Payment.TYPE },
        requiresUnsignedRequestWarning = unsigned && item.type == Ts12Payment.TYPE,
    ))
}
