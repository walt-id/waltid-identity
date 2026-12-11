package id.walt.wallet2.mobile.credentials

import id.walt.credentials.status.CredentialStatus
import id.walt.credentials.status.CredentialStatusPresentation
import id.walt.credentials.status.assess
import kotlin.time.Instant

/**
 * A stored credential and its status at a particular instant. Use [presentation] to display the assessment.
 *
 * @constructor Pair the stored credential with observations at [evaluatedAt]. The presentation uses that instant
 * for freshness.
 */
public data class CredentialWithStatus(
    /** Stored credential with its caller-supplied metadata. */
    public val credential: WalletCredential,
    /** Per-reference observations, unsupported methods and failures. */
    public val status: CredentialStatus,
    /** Time at which this credential status was evaluated. */
    public val evaluatedAt: Instant,
) {
    /** Shared display meaning, freshness, coverage and semantic revision. */
    public val presentation: CredentialStatusPresentation get() = assessment.presentation

    private val assessment = status.assess(evaluatedAt)
}
