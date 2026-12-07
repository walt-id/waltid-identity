package id.walt.wallet2.mobile.presentation

import id.walt.dcql.models.DcqlQuery
import id.walt.wallet2.data.credentialTypeMetadata
import id.walt.wallet2.mobile.internal.encodeJsonObject
import id.walt.openid4vp.clientidprefix.prefixes.ClientId
import id.walt.openid4vp.clientidprefix.prefixes.DecentralizedIdentifier
import id.walt.openid4vp.clientidprefix.prefixes.OpenIdFederation
import id.walt.openid4vp.clientidprefix.prefixes.PreRegistered
import id.walt.openid4vp.clientidprefix.prefixes.RedirectUri
import id.walt.openid4vp.clientidprefix.prefixes.Unsupported
import id.walt.openid4vp.clientidprefix.prefixes.VerifierAttestation
import id.walt.openid4vp.clientidprefix.prefixes.X509Hash
import id.walt.openid4vp.clientidprefix.prefixes.X509SanDns
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.wallet2.handlers.PreparedPresentationReview
import id.walt.wallet2.handlers.PresentationCredentialOption as CorePresentationCredentialOption
import id.walt.wallet2.handlers.PresentationCredentialRequirement as CorePresentationCredentialRequirement
import id.walt.wallet2.handlers.disclosureChoices
import id.walt.wallet2.mobile.credentials.CredentialSummary
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun CorePresentationCredentialOption.toPresentationCredentialOption(query: DcqlQuery): PresentationCredentialOption =
    PresentationCredentialOption(
        queryId = queryId,
        credential = CredentialSummary(
            id = credentialId,
            format = format,
            typeMetadataJson = credentialData.credentialTypeMetadata().encodeJsonObject(),
            issuer = issuer,
            subject = subject,
            label = label,
            metadataJson = metadata?.encodeJsonObject(),
        ),
        multiple = multiple,
        disclosureChoices = disclosureChoices(query.credentials.first { it.id == queryId }),
        disclosures = disclosures.map { disclosure ->
            PresentationDisclosure(
                path = disclosure.path,
                name = disclosure.name,
                valueJson = Json.encodeToString(JsonElement.serializer(), disclosure.value),
                displayValue = disclosure.value.displayValue(),
                disposition = disclosureDisposition(disclosure.selectivelyDisclosable, disclosure.required, disclosure.selectable, disclosure.requested),
            )
        },
    )

internal fun DcqlQuery.mobileRequirements(
    required: List<CorePresentationCredentialRequirement>,
): List<PresentationCredentialRequirement> =
    credentialSets?.takeIf { it.isNotEmpty() }?.map { PresentationCredentialRequirement(it.options, it.required) }
        ?: required.map { PresentationCredentialRequirement(it.options) }

internal fun WalletPresentResult.toPresentationResult(): PresentationResult {
    val json = verifierResponse?.let { Json.encodeToString(JsonElement.serializer(), it) }
    val status = httpStatus
    getUrl?.let {
        require(formPostHtml == null && transmissionSuccess == null && json == null && redirectTo == null && status == null)
        return PresentationResult.OpenUrl(it, deliverBefore)
    }
    formPostHtml?.let {
        require(transmissionSuccess == null && json == null && redirectTo == null && status == null)
        return PresentationResult.SubmitForm(it, deliverBefore)
    }
    return when {
        transmissionSuccess == true -> PresentationResult.Acknowledged(requireNotNull(json), redirectTo)
        status != null && status in 400..599 -> PresentationResult.HttpError(status, json)
        transmissionSuccess == false -> PresentationResult.Unconfirmed(status)
        else -> error("Presentation result has no protocol outcome")
    }
}

internal fun AuthorizationRequest.toPresentationRequest(
    preferredLocales: List<String>,
    resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
    responseEncryption: ResponseEncryption.Metadata? = null,
    transactionData: List<PresentationTransactionData> = emptyList(),
): PresentationRequest {
    val verifiedClientId = requireNotNull(clientId) {
            "A validated presentation request must contain client_id."
        }
    return PresentationRequest(
        clientId = verifiedClientId,
        verifierMetadata = verifierMetadata(resolvedAuthorizationRequest.effectiveClientMetadata, preferredLocales),
        requestAuthentication = resolvedAuthorizationRequest.toPresentationRequestAuthentication(),
        responseUri = requireNotNull(resolvedAuthorizationRequest.client.boundResponseDestination),
        state = state,
        nonce = requireNotNull(nonce) {
            "A validated presentation request must contain nonce."
        },
        responseEncryption = responseEncryption.toPresentationResponseEncryption(),
        transactionData = transactionData,
        responseMode = responseMode?.let { mode ->
            Json.encodeToString(OpenID4VPResponseMode.serializer(), mode).trim('"')
        },
    )
}

internal fun AuthorizationRequest.toPartialPresentationRequest(
    preferredLocales: List<String>,
    resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
    responseEncryption: ResponseEncryption.Metadata?,
): PartialPresentationRequest {
    val verifiedClientId = requireNotNull(clientId) {
            "A reportable invalid presentation request must contain client_id."
        }
    return PartialPresentationRequest(
        clientId = verifiedClientId,
        verifierMetadata = verifierMetadata(resolvedAuthorizationRequest.effectiveClientMetadata, preferredLocales),
        requestAuthentication = resolvedAuthorizationRequest.toPresentationRequestAuthentication(),
        responseUri = requireNotNull(resolvedAuthorizationRequest.client.boundResponseDestination),
        state = state,
        nonce = nonce,
        responseEncryption = responseEncryption.toPresentationResponseEncryption(),
    )
}

internal fun ResolvedAuthorizationRequest.toPresentationRequestAuthentication(): PresentationRequestAuthentication =
    when (this) {
        is ResolvedAuthorizationRequest.Plain -> PresentationRequestAuthentication.Unauthenticated
        is ResolvedAuthorizationRequest.UnsignedRequestObject -> PresentationRequestAuthentication.Unauthenticated
        is ResolvedAuthorizationRequest.AuthenticatedRequestObject -> PresentationRequestAuthentication.Authenticated(
            compactRequestObject = requestObject,
            algorithm = authentication.algorithm,
            keyId = authentication.keyId,
            clientIdentificationMethod = authentication.clientId.toClientIdentificationMethod(),
        )
    }

internal fun WalletPresentFunctionality2.OID4VPErrorCode.toPresentationErrorCode(): PresentationErrorCode = when (this) {
    WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED -> PresentationErrorCode.accessDenied
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST -> PresentationErrorCode.invalidRequest
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_CLIENT -> PresentationErrorCode.invalidClient
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_SCOPE -> PresentationErrorCode.invalidScope
    WalletPresentFunctionality2.OID4VPErrorCode.UNAUTHORIZED_CLIENT -> PresentationErrorCode.unauthorizedClient
    WalletPresentFunctionality2.OID4VPErrorCode.UNSUPPORTED_RESPONSE_TYPE -> PresentationErrorCode.unsupportedResponseType
    WalletPresentFunctionality2.OID4VPErrorCode.SERVER_ERROR -> PresentationErrorCode.serverError
    WalletPresentFunctionality2.OID4VPErrorCode.TEMPORARILY_UNAVAILABLE -> PresentationErrorCode.temporarilyUnavailable
    WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED -> PresentationErrorCode.vpFormatsNotSupported
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST_URI_METHOD -> PresentationErrorCode.invalidRequestUriMethod
    WalletPresentFunctionality2.OID4VPErrorCode.INVALID_TRANSACTION_DATA -> PresentationErrorCode.invalidTransactionData
    WalletPresentFunctionality2.OID4VPErrorCode.WALLET_UNAVAILABLE -> PresentationErrorCode.walletUnavailable
}

internal fun PreparedPresentationReview.toReviewedPresentationClaims() = ReviewedPresentationClaims(
    credentials = credentials.mapForReview { contribution ->
        PresentationCredentialClaims(
            contribution.queryId, contribution.credentialId, contribution.format,
            contribution.claims.toString(), contribution.wholeCredential,
            locations = contribution.locations.mapForReview { location ->
                PresentationClaimLocation(
                    JsonArray(location.sourcePath).toString(), JsonArray(location.receivedPath).toString(),
                    location.sharedBy, location.alwaysCarried, location.isBinary,
                    intentToRetain = intentToRetain(contribution.queryId, location.sourcePath),
                )
            },
        )
    },
    idTokenSubject = idTokenSubject,
)

private inline fun <T, R> List<T>.mapForReview(transform: (T) -> R): List<R> =
    buildList(size) { this@mapForReview.mapTo(this, transform) }

private fun JsonElement.displayValue(): String? =
    when (this) {
        is JsonPrimitive -> contentOrNull
        else -> toString()
    }

private fun ClientId.toClientIdentificationMethod(): ClientIdentificationMethod = when (this) {
    is PreRegistered -> ClientIdentificationMethod.PRE_REGISTERED
    is X509SanDns -> ClientIdentificationMethod.X509_SAN_DNS
    is X509Hash -> ClientIdentificationMethod.X509_HASH
    is DecentralizedIdentifier -> ClientIdentificationMethod.DECENTRALIZED_IDENTIFIER
    is VerifierAttestation -> ClientIdentificationMethod.VERIFIER_ATTESTATION
    is RedirectUri, is OpenIdFederation, is Unsupported -> error("Unexpected client identifier for an authenticated request")
}
