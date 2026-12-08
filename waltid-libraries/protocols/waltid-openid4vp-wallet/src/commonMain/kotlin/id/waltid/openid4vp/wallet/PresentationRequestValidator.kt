@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.waltid.openid4vp.wallet

import id.walt.dcql.models.DcqlQuery
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier.openid.transactiondata.DecodedTransactionData
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier.openid.transactiondata.validateRequestTransactionData
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import io.ktor.http.decodeURLQueryComponent

/**
 * Reason a wallet could not process a presentation request. Check whether the response channel
 * is safe before reporting anything to a verifier.
 *
 * @constructor Record the protocol code and a local explanation.
 */
data class PresentationRequestError(
    /** Error to report if the wallet can safely respond. */
    val code: WalletPresentFunctionality2.OID4VPErrorCode,
    /** Diagnostic text that can include request data. Avoid logging or displaying it verbatim. */
    val message: String,
)

/**
 * The wallet refused to send an error to an unsafe destination. Keep the failure local and ask for
 * a fresh request. See [authenticating a verifier](https://docs.walt.id/community-stack/mobile-wallet/security#authenticate-a-remote-verifier).
 *
 * @constructor Preserve both the request failure and the separate reason the wallet could not report it.
 */
class UnsafePresentationErrorResponseException(
    /** Original protocol failure. */
    val error: PresentationRequestError,
    /** Failed response-channel check. Also available as the exception cause. */
    val responseSafetyFailure: Exception,
) : IllegalArgumentException(
    "${error.code.code}: ${error.message}. Error response was not sent: ${responseSafetyFailure.message}",
    responseSafetyFailure,
)

/** Result of validating a resolved OpenID4VP request for this wallet implementation. */
sealed interface PresentationRequestValidationResult {
    data class Valid(
        val transactionData: List<DecodedTransactionData>,
    ) : PresentationRequestValidationResult

    data class Invalid(
        val error: PresentationRequestError,
    ) : PresentationRequestValidationResult
}

/** How the wallet will deliver the presentation or protocol error. */
enum class PresentationValidationTransport {
    /** HTTP redirect / `response_uri`. Destination binding is required before a reportable error. */
    Http,
    /** Digital Credentials API. Origin rules stay in [DcApiWallet]; HTTP destinations do not apply. */
    DigitalCredentialsApi,
}

/**
 * Validates wallet capabilities and request semantics after request resolution.
 *
 * Invalid results are safe to return through a signed request's response channel or an unsigned request's
 * client-bound redirect URI. An unsafe error response throws [UnsafePresentationErrorResponseException]
 * carrying both the protocol error and the response-safety failure.
 */
object PresentationRequestValidator {
    /**
     * @param formatCapabilities resolved lazily, and only for the format/algorithm decision below.
     *   Establishing them can require resolving the wallet's signing key, and a request that is already
     *   invalid for a key-independent reason must report that reason rather than a wallet-local
     *   key-resolution failure.
     *   Pass `null` to run only key-independent request validation (nonce, response type, DCQL shape,
     *   transaction_data) — used by non-signing continuation steps such as send-response.
     */
    fun validate(
        resolvedRequest: ResolvedAuthorizationRequest,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        formatCapabilities: (() -> WalletPresentationFormatRegistry.RuntimeCapabilities)? = {
            WalletPresentationFormatRegistry.defaultCapabilities()
        },
        transport: PresentationValidationTransport = PresentationValidationTransport.Http,
    ): PresentationRequestValidationResult {
        val request = resolvedRequest.authorizationRequest
        fun invalid(
            code: WalletPresentFunctionality2.OID4VPErrorCode,
            message: String,
        ): PresentationRequestValidationResult.Invalid {
            val error = PresentationRequestError(code, message)
            if (transport == PresentationValidationTransport.Http) {
                requireErrorResponseCanBeSent(resolvedRequest, error)
            }
            return PresentationRequestValidationResult.Invalid(error)
        }

        if (transport == PresentationValidationTransport.Http && request.hasForbiddenRedirect()) {
            return invalid(
                WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
                "A direct post request must omit redirect_uri",
            )
        }
        if (request.nonce.isNullOrBlank()) {
            return invalid(
                WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
                "Authorization Request nonce is required",
            )
        }
        if (request.responseType !in supportedResponseTypes) {
            return invalid(
                WalletPresentFunctionality2.OID4VPErrorCode.UNSUPPORTED_RESPONSE_TYPE,
                "Unsupported response_type '${request.responseType?.responseType}'",
            )
        }

        val query = request.dcqlQuery ?: return invalid(
            code = if (request.scope != null) {
                WalletPresentFunctionality2.OID4VPErrorCode.INVALID_SCOPE
            } else {
                WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST
            },
            message = if (request.scope != null) {
                "Scope-based DCQL is not configured for this wallet"
            } else {
                "Authorization Request must contain dcql_query"
            },
        )
        runCatching(query::precheck).exceptionOrNull()?.let { error ->
            return invalid(
                WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
                error.message ?: "Invalid dcql_query",
            )
        }

        if (formatCapabilities != null) {
            val requestedFormats = query.credentials
                .mapNotNull { credentialQuery -> WalletPresentationFormatRegistry.resolve(credentialQuery.format.id.first()) }
                .toSet()
            val capabilities = formatCapabilities()
            val verifierFormats = resolvedRequest.effectiveClientMetadata?.vpFormatsSupported
            val walletSupportsRequestedFormat = requestedFormats.any(capabilities.supportedFormats::contains)
            val verifierSupportsRequestedFormat = verifierFormats?.let {
                WalletPresentationFormatRegistry.supportsAny(
                    verifierFormats = it,
                    capabilities = capabilities,
                    requestedFormats = requestedFormats,
                )
            } ?: true
            if (!walletSupportsRequestedFormat || !verifierSupportsRequestedFormat) {
                return invalid(
                    WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED,
                    "The wallet supports none of the presentation formats requested by the verifier",
                )
            }
        }

        val transactionData = runCatching {
            validateRequestTransactionData(
                transactionData = request.transactionData,
                typeRegistry = transactionDataTypeRegistry,
                credentialQueriesById = query.credentials.associateBy { it.id },
            )
        }.getOrElse { error ->
            return invalid(
                WalletPresentFunctionality2.OID4VPErrorCode.INVALID_TRANSACTION_DATA,
                error.message ?: "Invalid transaction_data",
            )
        }

        if (transport == PresentationValidationTransport.Http) {
            requireUsableResponse(resolvedRequest)
        }
        return PresentationRequestValidationResult.Valid(transactionData)
    }

    /**
     * Validates the wallet-dependent part of `transaction_data` after credential matching.
     * Each transaction item must reference at least one DCQL query the wallet can satisfy.
     */
    fun validateTransactionDataCredentialAvailability(
        transactionData: List<DecodedTransactionData>,
        availableCredentialQueryIds: Set<String>,
    ): PresentationRequestError? = transactionData
        .firstOrNull { decoded ->
            decoded.transactionData.credentialIds.none(availableCredentialQueryIds::contains)
        }
        ?.let {
            PresentationRequestError(
                code = WalletPresentFunctionality2.OID4VPErrorCode.INVALID_TRANSACTION_DATA,
                message = "The transaction_data references no credential available in the wallet",
            )
        }

    /** Validates whether the wallet can satisfy every required DCQL credential combination. */
    fun validateCredentialAvailability(
        query: DcqlQuery,
        availableCredentialQueryIds: Set<String>,
    ): PresentationRequestError? {
        val requirementsSatisfied = query.credentialSets
            ?.takeIf { it.isNotEmpty() }
            ?.filter { it.required }
            ?.all { set ->
                set.options.any { option ->
                    option.isNotEmpty() && option.all(availableCredentialQueryIds::contains)
                }
            }
            ?: query.credentials.all { it.id in availableCredentialQueryIds }

        return if (requirementsSatisfied) {
            null
        } else {
            PresentationRequestError(
                code = WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED,
                message = "The wallet has no credential combination that satisfies this request",
            )
        }
    }

    /**
     * Requires an authenticated or client-bound destination before exposing an error as reportable.
     * A valid preview needs this check only if the caller later rejects it.
     */
    fun requireErrorResponseCanBeSent(resolvedRequest: ResolvedAuthorizationRequest) {
        requireUsableResponse(resolvedRequest)
        require(resolvedRequest.client.responseDestinationAuthenticated) {
            "An Authorization Request must bind its response destination before an error response can be sent safely"
        }
    }

    /** Applies the same safety gate while retaining an already established protocol error. */
    fun requireErrorResponseCanBeSent(
        resolvedRequest: ResolvedAuthorizationRequest,
        error: PresentationRequestError,
    ) {
        try {
            requireErrorResponseCanBeSent(resolvedRequest)
        } catch (failure: IllegalArgumentException) {
            throw UnsafePresentationErrorResponseException(error, failure)
        } catch (failure: UnsupportedOperationException) {
            throw UnsafePresentationErrorResponseException(error, failure)
        }
    }

    private fun requireUsableResponse(resolved: ResolvedAuthorizationRequest) {
        val request = resolved.authorizationRequest
        require(!request.clientId.isNullOrBlank()) {
            "Authorization Request client_id is required"
        }
        val destination = request.requireHttpDestination(request.requireWalletResponseMode())
        if (resolved.client.responseDestinationAuthenticated) {
            require(destination == resolved.client.boundResponseDestination) {
                "Authorization Request destination differs from the authenticated destination"
            }
        }
    }

    private val supportedResponseTypes = setOf(
        OpenID4VPResponseType.VP_TOKEN,
        OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
    )
}

internal fun AuthorizationRequest.walletResponseMode(): OpenID4VPResponseMode? =
    responseMode ?: when (responseType) {
        OpenID4VPResponseType.VP_TOKEN,
        OpenID4VPResponseType.VP_TOKEN_ID_TOKEN,
        -> OpenID4VPResponseMode.FRAGMENT

        OpenID4VPResponseType.CODE -> OpenID4VPResponseMode.QUERY
        null -> null
    }

internal fun AuthorizationRequest.requireWalletResponseMode(): OpenID4VPResponseMode =
    requireNotNull(walletResponseMode()) { "Authorization Request response mode cannot be determined" }

internal fun AuthorizationRequest.hasForbiddenRedirect(): Boolean =
    responseMode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES && redirectUri != null

// OpenID4VP 1.0 §8.2 permits only an invalid_request reply to a bound direct post
// destination when redirect_uri is also present. Redirect flows have no such fallback.
internal fun AuthorizationRequest.httpDestination(mode: OpenID4VPResponseMode? = walletResponseMode()): String? {
    if (mode in OpenID4VPResponseMode.DC_API_RESPONSES) return null
    if (mode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) return responseUri
    require(responseUri == null || redirectUri == null) {
        "Authorization Request cannot contain both response_uri and redirect_uri"
    }
    return redirectUri
}

internal fun AuthorizationRequest.requireHttpDestination(mode: OpenID4VPResponseMode): String {
    if (mode in OpenID4VPResponseMode.DC_API_RESPONSES) {
        throw UnsupportedOperationException("Digital Credentials API response modes are not supported by this wallet flow")
    }
    val destination = httpDestination(mode)
    require(!destination.isNullOrBlank()) {
        val parameter = if (mode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) "response_uri" else "redirect_uri"
        "Authorization Request $parameter is required; an error response cannot be sent safely"
    }
    if (mode !in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) {
        // RFC 6749 §3.1.2 permits an existing query, but no fragment. Refuse ambiguous
        // response fields before signing, including when reporting an error to a registered URI.
        require(destination.isAbsoluteContinuation() && '#' !in destination) {
            "redirect_uri must be an absolute callback without a fragment"
        }
        val query = destination.substringAfter('?', "")
        require(query.splitToSequence('&').none { it.substringBefore('=').decodeURLQueryComponent() in responseNames }) {
            "redirect_uri already contains an authorization response parameter"
        }
    }
    return destination
}

private val responseNames = setOf("vp_token", "id_token", "state", "error", "error_description", "error_uri")
