package id.walt.walletdemo.compose.logic

/** SDK-owned effective values. Received paths describe the payload; source paths own metadata/controls. */
data class WalletDemoPreparedClaimReview(
    val credentials: List<WalletDemoCredentialClaims>,
    val retained: WalletDemoRetainedPresentation? = null,
    val signInIdentity: WalletDemoSignInIdentity? = null,
    val transactions: List<ClaimGroup>? = null,
    val payment: WalletDemoPaymentReview = WalletDemoPaymentReview.NotRequired,
)

/** Additional identity in a signed ID token. Keep the full values available for review. */
sealed interface WalletDemoSignInIdentity {
    val subject: String
    class Did(override val subject: String, val keyId: String) : WalletDemoSignInIdentity
    class JwkThumbprint(override val subject: String, val publicKeyJwk: String) : WalletDemoSignInIdentity
}

/** The mobile SDK owns the decision and rechecks it after native authorization. */
class WalletDemoRetainedPresentation(
    val statuses: WalletDemoCredentialStatuses,
    val submit: suspend () -> WalletDemoOperationResult,
)
data class WalletDemoCredentialClaims(
    val queryId: String,
    val credentialId: String,
    val format: String,
    val claimsJson: String,
    val wholeCredential: Boolean,
    val locations: List<WalletDemoClaimLocation>,
)
data class WalletDemoClaimLocation(
    val sourcePathJson: String,
    val receivedPathJson: String,
    val sharedBy: List<String>,
    val alwaysCarried: Boolean,
    val isBinary: Boolean = false,
    val intentToRetain: Boolean? = null,
)

sealed interface WalletDemoClaimReview {
    data object Legacy : WalletDemoClaimReview
    data class Loading(val previous: Ready? = null) : WalletDemoClaimReview
    data class Ready(val review: WalletDemoPreparedClaimReview, val groups: List<EffectiveSharingGroup>) : WalletDemoClaimReview
    data class Failed(val message: String) : WalletDemoClaimReview
}
val WalletDemoClaimReview.canConfirm: Boolean get() = this is WalletDemoClaimReview.Legacy || this is WalletDemoClaimReview.Ready

internal val WalletDemoClaimReview.previousReady: WalletDemoClaimReview.Ready?
    get() = when (this) {
        is WalletDemoClaimReview.Ready -> this
        is WalletDemoClaimReview.Loading -> previous
        else -> null
    }
