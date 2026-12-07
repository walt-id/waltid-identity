package id.walt.wallet2.mobile.presentation

/**
 * OAuth 2.0 and OpenID4VP 1.0 authorization error codes supported by the wallet.
 *
 * Apps should use [accessDenied] when the user declines, the wallet has no requested credential,
 * or user authentication fails. The remaining values describe protocol or availability failures
 * and should not be presented as end-user choices.
 */
public enum class PresentationErrorCode(
    /** Error code returned to the verifier. */
    public val errorCode: String,
) {
    /** Use when the holder declines, authentication fails or the wallet lacks a requested credential. */
    accessDenied("access_denied"),
    /** The authorization request is malformed or has invalid parameters. */
    invalidRequest("invalid_request"),
    /** The wallet could not identify or authenticate the requesting client. */
    invalidClient("invalid_client"),
    /** The request specifies an invalid or unsupported scope. */
    invalidScope("invalid_scope"),
    /** The identified client lacks permission for the requested flow. */
    unauthorizedClient("unauthorized_client"),
    /** The wallet cannot produce the requested response type. */
    unsupportedResponseType("unsupported_response_type"),
    /** An unexpected internal error prevented the wallet from fulfilling the request. */
    serverError("server_error"),
    /** A temporary condition prevented fulfillment. The verifier may try again later. */
    temporarilyUnavailable("temporarily_unavailable"),
    /** The wallet cannot satisfy the requested presentation formats. */
    vpFormatsNotSupported("vp_formats_not_supported"),
    /** The wallet cannot use the requested method to retrieve the Request Object. */
    invalidRequestUriMethod("invalid_request_uri_method"),
    /** The wallet cannot accept the supplied transaction data. */
    invalidTransactionData("invalid_transaction_data"),
    /** The wallet is unavailable to process this request. */
    walletUnavailable("wallet_unavailable"),
}
