package id.walt.wallet2.mobile.presentation

import id.walt.wallet2.consent.PreparedPaymentConsent
import id.walt.wallet2.handlers.RetainedPresentationReview
import id.walt.wallet2.handlers.SubmitPresentationRequest
import id.walt.wallet2.status.WalletCredentialStatus

/** Wallet-issued remote presentation review. Show the claims, additional identity, advisories and payment before submission. */
public class PresentationReview internal constructor(internal val retained: RetainedPresentationReview<SubmitPresentationRequest>) {
    /** Effective disclosures, including any additional data the credential format carries. */
    public val claims: ReviewedPresentationClaims = retained.claims.toReviewedPresentationClaims()
    /** Local status of each selected credential at review time. */
    public val statuses: List<WalletCredentialStatus> get() = retained.status.credentials
    /** Authenticated payment terms for requests that require payment consent. */
    public val payment: PreparedPaymentConsent? get() = retained.payment
}
