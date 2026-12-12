package id.walt.wallet2.handlers

import id.walt.crypto.keys.DirectSerializedKey
import id.walt.errors.ClientFacingError
import id.walt.errors.ClientRequestException
import id.walt.errors.HttpStatusError
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import io.ktor.http.Url
import kotlinx.serialization.Serializable

/**
 * Selection for the shared retained-request handlers. Mobile callers submit the wallet-issued review instead.
 *
 * @constructor Keep the handle and all choices together. Changing a choice requires new review.
 */
@Serializable
data class SubmitPresentationRequest(
    /** Opaque token for this open wallet and resolved request. Keep it private. */
    val previewHandle: PresentationPreviewHandle,
    /** Chosen query and wallet credential pairs. Supply at least one and respect each query’s return limit. */
    val selectedCredentialOptions: List<PresentationCredentialSelection>,
    /** Optional disclosure tokens scoped to the selected pairs. Null uses the first matching alternative. An empty list requests only required claims, where allowed. */
    val selectedDisclosureOptions: List<PresentationDisclosureSelection>? = null,
    /** If supplied, must match the preview key. Null keeps that key. */
    val keyId: String? = null,
    /** Holder DID hint. Defaults to the wallet DID. Credential binding can require a particular signing key. */
    val did: String? = null,
    /** Policy enforcement switch for engines with supplied holder policies. This selection alone installs no policy. */
    val runPolicies: Boolean? = null,
    /** Revision returned by separate payment preparation for these exact choices. Required when that policy applies. */
    val paymentConsentRevision: String? = null,
)

/**
 * Explicit refusal for a retained request. Can contact the verifier and consumes the handle.
 *
 * @constructor Use only after the holder chooses to reply. Discard locally to leave silently.
 */
@Serializable
data class RejectPresentationRequest(
    /** Opaque token for this open wallet and resolved request. Keep it private. */
    val previewHandle: PresentationPreviewHandle,
    /** Defaults to access_denied for a valid request. A classified invalid request fixes its own code. */
    val errorCode: String? = null,
    /** Optional text disclosed to the verifier for a valid request. Omit private diagnostics. Ignored for classified errors. */
    val errorDescription: String? = null,
)

/**
 * Reject a presentation by re-resolving the original request URL (no preview handle / session).
 *
 * @constructor Use only when the caller can authorize a reply to the newly resolved request.
 */
@Serializable
data class RejectPresentationByRequestUrlRequest(
    /** Original untrusted OpenID4VP URL. Resolution can fetch a Request Object. */
    val requestUrl: Url,
    /** Optional refusal code. A detected protocol error takes precedence. */
    val errorCode: String? = null,
    /** Optional public error text. Omit private diagnostics. */
    val errorDescription: String? = null,
)

/**
 * Selected cards and disclosures for the retained system request.
 *
 * @constructor Keep the platform request ID with the choices reviewed by the holder.
 */
data class SubmitDcApiPresentationRequest(
    /** Opaque token for this open wallet and resolved request. Keep it private. */
    val requestId: String,
    /** Chosen query and wallet credential pairs. Supply at least one and respect each query’s return limit. */
    val selectedCredentialOptions: List<PresentationCredentialSelection>,
    /** Optional disclosure tokens scoped to the selected pairs. Null uses the first matching alternative. An empty list requests only required claims, where allowed. */
    val selectedDisclosureOptions: List<PresentationDisclosureSelection>? = null,
    /** Holder DID hint. Defaults to the wallet DID. Credential binding can require a particular signing key. */
    val did: String? = null,
    /** Revision returned by separate payment preparation for these exact choices. Required when that policy applies. */
    val paymentConsentRevision: String? = null,
)

/**
 * The retained request is unavailable. Start with a new preview and obtain fresh consent.
 *
 * @constructor Signals loss of the wallet preview needed to respond.
 */
class MissingPresentationPreviewException :
    IllegalStateException("Presentation request preview expired or was not found; preview the request again before responding."),
    HttpStatusError, ClientFacingError {
    override val status: Int get() = 404
}

/**
 * The requested transaction cannot be authorized. Stop submission.
 *
 * @constructor Supply a client-safe explanation of the invalid transaction data.
 */
class InvalidPresentationTransactionDataException(
    /** Reason returned to the caller. Omit transaction values and internal diagnostics. */
    val reason: String,
) :
    ClientRequestException("Presentation request is invalid (invalid_transaction_data): $reason")

/**
 * Builds a VP token after re-resolving [requestUrl].
 *
 * [requestUrl] is re-resolved and revalidated server-side so DCQL / nonce / transaction
 * data are never taken from a client-echoed [AuthorizationRequest].
 *
 * Prefer [selectedCredentialOptions] (+ optional [selectedDisclosureOptions]) for consent UIs.
 * [selectedCredentialIds] remains for the legacy resolve → match → build path.
 *
 * After a stateless preview, pass the Ready `keyId` here so build uses the same signing key
 * that preview validated against.
 *
 * @constructor Supply the original URL and exact choices. The caller must bind the fresh resolution to the holder’s decision.
 */
@Serializable
data class BuildVpTokenRequest(
    /**
     * Original OpenID4VP request URL from preview / resolve-request.
     * Re-resolved on every call; do not echo the preview [AuthorizationRequest].
     */
    override val requestUrl: Url,
    /**
     * User-selected credential options (queryId + credentialId), preferred for consent UIs.
     * When non-empty, takes precedence over [selectedCredentialIds][BuildVpTokenRequest.selectedCredentialIds].
     */
    val selectedCredentialOptions: List<PresentationCredentialSelection> = emptyList(),
    /** Optional selectively disclosable claim paths for the selected credentials. */
    val selectedDisclosureOptions: List<PresentationDisclosureSelection>? = null,
    /**
     * Legacy credential IDs grouped by DCQL query ID (from match-credentials-from-store).
     * Used when [selectedCredentialOptions][BuildVpTokenRequest.selectedCredentialOptions] is empty.
     */
    val selectedCredentialIds: Map<String, List<String>> = emptyMap(),
    /** Optional inline signing key. Takes precedence over the wallet key ID. */
    val key: DirectSerializedKey? = null,
    /** Wallet signing key ID. Omit for the wallet default. An inline key takes precedence. */
    val keyId: String? = null,
    /** DID to use as holder binding. Defaults to the wallet's default DID. */
    val did: String? = null,
) : VpRequestSource

/**
 * Sensitive signed proof material prepared for a separate send step. No response has been delivered.
 *
 * @constructor Keep both tokens with the exact resolution and consent that produced them.
 */
@Serializable
data class BuildVpTokenResult(
    /** The serialized `vp_token` JSON string, ready for [SendAuthorizationResponseRequest]. */
    val vpToken: String,
    /** The Self-Issued ID Token for SIOPv2 flows, or null for plain vp_token flows. */
    val idToken: String? = null,
)

/**
 * Request to send the authorization response to the verifier.
 *
 * Final step of the manual presentation flow. [requestUrl] is re-resolved and revalidated
 * so response destination / mode / encryption come from the verifier, not the client.
 *
 * @constructor Supply tokens approved for this exact destination and request. The handler resolves the URL again.
 */
@Serializable
data class SendAuthorizationResponseRequest(
    /**
     * Original OpenID4VP request URL from preview.
     * Re-resolved on every call; do not echo the preview [AuthorizationRequest].
     */
    override val requestUrl: Url,
    /** The VP token from [WalletPresentationHandler.buildVpToken]. */
    val vpToken: String,
    /** The ID token from [WalletPresentationHandler.buildVpToken], or null. */
    val idToken: String? = null,
) : VpRequestSource
