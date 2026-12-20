package id.walt.wallet2.mobile.digitalcredentials

import id.waltid.openid4vp.wallet.ResolvedDcApiRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.wallet2.mobile.presentation.PresentationTransactionData
import id.walt.wallet2.mobile.presentation.verifierMetadata
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal fun DcApiCredentialResponse.toDigitalCredentialResponse(requestId: String? = null): DigitalCredentialResponse =
    DigitalCredentialResponse(
        requestId = requestId,
        protocol = protocol,
        dataJson = Json.encodeToString(JsonObject.serializer(), data),
        deliverBefore = deliverBefore,
    )

internal fun ResolvedDcApiRequest.toDigitalCredentialRequestInfo(
    preferredLocales: List<String>,
    transactionData: List<PresentationTransactionData> = emptyList(),
): DigitalCredentialRequestInfo =
    DigitalCredentialRequestInfo(
        clientId = authorizationRequest.clientId,
        verifierMetadata = authorizationRequest.verifierMetadata(effectiveClientMetadata, preferredLocales),
        nonce = requireNotNull(authorizationRequest.nonce) {
            "A validated Digital Credentials request must contain nonce."
        },
        responseMode = authorizationRequest.responseMode?.let { mode ->
            Json.encodeToString(OpenID4VPResponseMode.serializer(), mode).trim('"')
        },
        transactionData = transactionData,
    )
