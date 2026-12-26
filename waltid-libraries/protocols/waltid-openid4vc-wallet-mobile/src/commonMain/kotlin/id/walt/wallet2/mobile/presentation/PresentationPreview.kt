package id.walt.wallet2.mobile.presentation

import id.walt.wallet2.mobile.Wallet

/**
 * Preview of an OpenID4VP presentation request before the wallet submits a VP token.
 *
 * See [choosing cards and claims](https://docs.walt.id/community-stack/mobile-wallet/present-credentials#choose-cards-and-claims) and the [OpenID4VP selection rules](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-6.4).
 *
 * @constructor Keep the wallet-issued handle with its request and matches. Reconstructing this value cannot
 * recreate a retained request.
 */
public data class PresentationPreview(
    /**
     * Pass to [Wallet.reviewPresentation] before approval, [Wallet.rejectPresentation] to reply with an error,
     * or [Wallet.discardPresentationPreview] to dismiss locally.
     */
    val previewHandle: PresentationPreviewHandle,
    /** Verifier, protocol, and transaction metadata extracted from the request. */
    val request: PresentationRequest,
    /** Wallet-local credentials that can satisfy the presentation request. */
    val credentialOptions: List<PresentationCredentialOption>,
    /** DCQL credential sets. Satisfy every required set and omit or complete each optional one. */
    val credentialRequirements: List<PresentationCredentialRequirement> = emptyList(),
)

/** Result of resolving and validating an OpenID4VP request for presentation preview. */
public sealed interface PresentationPreviewResult {
    /**
     * Choose cards and review the resulting disclosure, send an explicit refusal, or dismiss locally.
     *
     * @constructor Supply the retained preview for selection. Ask for approval only after reviewing the
     * effective disclosure.
     */
    public data class Ready(
        /** Presentation request metadata and matching wallet credentials available for review. */
        public val preview: PresentationPreview,
    ) : PresentationPreviewResult

    /**
     * The request cannot be fulfilled, but the detected protocol error can be returned after user interaction.
     *
     * @constructor Preserve the destination, protocol error and handle so the holder can choose between replying
     * and local dismissal.
     */
    public data class Invalid(
        /** Opaque handle required to reject or discard this reviewed request. */
        public val previewHandle: PresentationPreviewHandle,
        /** Validated response destination and request context to show before returning the error. */
        public val request: PartialPresentationRequest,
        /** Standard OpenID4VP error detected by the wallet. */
        public val errorCode: PresentationErrorCode,
        /** Local diagnostic for the wallet UI. The wallet does not send this text automatically. */
        public val message: String,
    ) : PresentationPreviewResult
}

/**
 * Opaque presentation preview handle. It is valid only for the wallet that created it.
 *
 * @constructor Wrap the nonblank token returned by [Wallet.previewPresentation]. Closing the wallet clears its
 * previews.
 */
public data class PresentationPreviewHandle(
    /**
     * Private token from [Wallet.previewPresentation] for review, refusal or dismissal on the same open wallet.
     * Obtain a fresh preview after close.
     */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "Presentation preview handle must not be blank" }
    }

    /** Wallet-scoped entry for inspecting or reporting this request during consent. */
    public val historyEntryId: String get() = id.walt.wallet2.handlers.PresentationPreviewHandle(value).historyEntryId

    /** Returns a redacted representation that does not reveal [value]. */
    public override fun toString(): String = "PresentationPreviewHandle(<redacted>)"
}
