package id.walt.wallet2.handlers

import id.walt.crypto.keys.DirectSerializedKey
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.PresentationRequestError
import id.waltid.openid4vp.wallet.ResolvedDcApiRequest
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import io.ktor.http.Url
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Request for a consent preview of an OpenID4VP authorization request.
 *
 * [key] (inline) takes precedence over [keyId] for wallet capability advertisement and format
 * validation during preview. Defaults to the wallet's default signing key.
 *
 * @constructor Supply the original URL and, when needed, the signing key to use for capability checks.
 */
@Serializable
data class PreviewPresentationRequest(
    /** Original untrusted OpenID4VP URL. Resolution can fetch a Request Object. */
    val requestUrl: Url,
    /** Inline signing key; takes precedence over [keyId][PreviewPresentationRequest.keyId]. */
    val key: DirectSerializedKey? = null,
    /** Wallet signing key ID. Omit for the wallet default. An inline key takes precedence. */
    val keyId: String? = null,
)

/** A wallet-bound request that can be reviewed or explicitly refused. Unsafe destinations fail locally. */
sealed interface PreviewPresentationResult {
    /** Opaque token for this open wallet and resolved request. Keep it private. */
    val handle: PresentationPreviewHandle
    /** Retained request, authentication evidence and bound response destination. Check the effective client metadata separately from trust. */
    val resolvedAuthorizationRequest: ResolvedAuthorizationRequest
    /** Resolved parameters for inspection. A plain request can be unsigned. */
    val authorizationRequest: AuthorizationRequest
        get() = resolvedAuthorizationRequest.authorizationRequest

    /**
     * Validated request and matching options for review. Use the issued handle on the same open wallet.
     *
     * @constructor Preserve the validated context and the available choices. Constructing a result creates no wallet session.
     */
    data class Ready(
        /** Opaque token for this open wallet and resolved request. Keep it private. */
        override val handle: PresentationPreviewHandle,
        /** Retained request, authentication evidence and bound response destination. Check the effective client metadata separately from trust. */
        override val resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
        /** Response-encryption selection derived from this resolved request, or `null` for a plain response. */
        val responseEncryption: ResponseEncryption.Metadata?,
        /** Matching cards grouped by query ID. A single-return query can offer several cards. */
        val credentialOptions: List<PresentationCredentialOption>,
        /** Mandatory query combinations. The resolved DCQL query also records optional sets. */
        val credentialRequirements: List<PresentationCredentialRequirement>,
        /** Validated transaction items in request order. Each needs exactly one selected authorizing credential. */
        val transactionData: List<PresentationTransactionDataItem>,
    ) : PreviewPresentationResult

    /**
     * Reportable failure. No credential submission is available. Use the issued handle on the same open wallet.
     *
     * @constructor Keep the protocol error with the request that caused it. Constructing a result creates no wallet session.
     */
    data class Invalid(
        /** Opaque token for this open wallet and resolved request. Keep it private. */
        override val handle: PresentationPreviewHandle,
        /** Retained request, authentication evidence and bound response destination. Check the effective client metadata separately from trust. */
        override val resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
        /** Detected protocol error. Offer a reply only after checking the destination and asking the holder. */
        val error: PresentationRequestError,
    ) : PreviewPresentationResult
}

/**
 * Stateless consent-preview result for HTTP APIs that must not retain a server-side preview session.
 *
 * Same UI payload as [PreviewPresentationResult], but without a [PresentationPreviewHandle].
 * [authorizationRequest] is returned for display / technical details only — callers must **not**
 * echo it into [WalletPresentationHandler.buildVpToken] or [WalletPresentationHandler.sendAuthorizationResponse]. Complete the flow by passing the
 * original `requestUrl` to those steps (or [WalletPresentationHandler.rejectPresentationByRequestUrl]).
 */
sealed interface StatelessPreviewPresentationResult {
    /** Resolved parameters for inspection. A plain request can be unsigned. */
    val authorizationRequest: AuthorizationRequest

    /**
     * Validated request and matching options for review. A later URL resolution can differ.
     *
     * @constructor Preserve the validated context and the available choices.
     */
    data class Ready(
        /** Resolved parameters for inspection. A plain request can be unsigned. */
        override val authorizationRequest: AuthorizationRequest,
        /** Effective preview key. Pass this same ID when building the proof. */
        val keyId: String,
        /** Selected protection for the reply. Null means a plain response. */
        val responseEncryption: ResponseEncryption.Metadata?,
        /** Matching cards grouped by query ID. A single-return query can offer several cards. */
        val credentialOptions: List<PresentationCredentialOption>,
        /** Mandatory query combinations. The resolved DCQL query also records optional sets. */
        val credentialRequirements: List<PresentationCredentialRequirement>,
        /** Validated transaction items in request order. Each needs exactly one selected authorizing credential. */
        val transactionData: List<PresentationTransactionDataItem>,
    ) : StatelessPreviewPresentationResult

    /**
     * Reportable failure. No credential submission is available. A later URL resolution can differ.
     *
     * @constructor Keep the protocol error with the request that caused it.
     */
    data class Invalid(
        /** Resolved parameters for inspection. A plain request can be unsigned. */
        override val authorizationRequest: AuthorizationRequest,
        /** Detected protocol error. Offer a reply only after checking the destination and asking the holder. */
        val error: PresentationRequestError,
    ) : StatelessPreviewPresentationResult
}

/**
 * Input from the platform Digital Credentials API.
 *
 * @constructor Keep the platform-verified origin and restrict matching to the chosen registry entries when supplied.
 */
data class PreviewDcApiPresentationRequest(
    /** Platform protocol identifier for the OpenID4VP request. */
    val protocol: String,
    /** Protocol request object supplied by the platform. */
    val data: JsonObject,
    /** Caller origin established by the platform. Never derive it from untrusted request contents. */
    val origin: String,
    /** Wallet IDs allowed by the picker. Null allows discovery across the stores. An empty set allows none. */
    val eligibleCredentialIds: Set<String>? = null,
)

/** An opt-in preview for adapters that can offer a platform error to the holder. Nothing is sent. */
sealed interface PreviewDcApiPresentationOutcome {
    /** A normal preview. The holder still needs to review and approve disclosure. */
    class Ready internal constructor(val preview: PreviewDcApiPresentationResult) : PreviewDcApiPresentationOutcome

    /**
     * Unrestricted discovery could not satisfy a required credential combination. Keep this local.
     * The wallet has no holder decision to report and no platform response to send.
     */
    data object HolderInteractionRequired : PreviewDcApiPresentationOutcome

    /**
     * A request-only error detected before accessing keys or credentials. Let the holder decide
     * whether to reply through the same platform interaction (OpenID4VP 1.0 §15.9.2). Never send
     * local diagnostics or turn authentication, selection or storage failures into responses.
     */
    class RequestError internal constructor(
        request: PreviewDcApiPresentationRequest,
        val responseMode: OpenID4VPResponseMode,
        internal val error: PresentationRequestError,
    ) : PreviewDcApiPresentationOutcome {
        val origin: String = DcApiWallet.canonicalizePlatformOrigin(request.origin)
        val response: DcApiCredentialResponse = DcApiWallet.buildErrorResponse(
            DcApiRequestProtocol.fromValue(request.protocol), error.code,
        )
    }
}

/**
 * Retained system request and choices. Return a successful response through the platform.
 *
 * @constructor Keep the issued ID with the resolved request. A reconstructed result cannot create a session.
 */
data class PreviewDcApiPresentationResult(
    /** Opaque token for this open wallet and resolved request. Keep it private. */
    val requestId: String,
    /** Platform origin, request parameters and authentication evidence for this interaction. */
    val resolvedRequest: ResolvedDcApiRequest,
    /** Matching cards grouped by query ID. A single-return query can offer several cards. */
    val credentialOptions: List<PresentationCredentialOption>,
    /** Mandatory query combinations. The resolved DCQL query also records optional sets. */
    val credentialRequirements: List<PresentationCredentialRequirement>,
    /** Validated transaction items in request order. Each needs exactly one selected authorizing credential. */
    val transactionData: List<PresentationTransactionDataItem>,
)
