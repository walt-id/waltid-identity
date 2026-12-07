package id.walt.wallet2.mobile.presentation

import id.walt.wallet2.handlers.PresentationTransactionDataItem
import id.walt.wallet2.handlers.PreviewPresentationResult
import id.walt.wallet2.mobile.internal.encodeJsonObject
import id.waltid.openid4vp.wallet.UnsafePresentationErrorResponseException
import id.waltid.openid4vp.wallet.response.ResponseEncryption

internal suspend fun PreviewPresentationResult.toPresentationPreviewResult(
    preferredLocales: List<String>,
    transactionDataProfiles: List<TransactionDataProfile>,
): PresentationPreviewResult = when (this) {
    is PreviewPresentationResult.Invalid ->
        PresentationPreviewResult.Invalid(
            previewHandle = PresentationPreviewHandle(handle.value),
            request = authorizationRequest.toPartialPresentationRequest(
                preferredLocales = preferredLocales,
                resolvedAuthorizationRequest = resolvedAuthorizationRequest,
                responseEncryption = try {
                    ResponseEncryption.resolveCrypto2(resolvedAuthorizationRequest)?.metadata()
                } catch (failure: IllegalArgumentException) {
                    throw UnsafePresentationErrorResponseException(error, failure)
                },
            ),
            errorCode = error.code.toPresentationErrorCode(),
            message = error.message,
        )

    is PreviewPresentationResult.Ready -> {
        val query = requireNotNull(authorizationRequest.dcqlQuery)
        PresentationPreviewResult.Ready(
            PresentationPreview(
                previewHandle = PresentationPreviewHandle(handle.value),
                request = authorizationRequest.toPresentationRequest(
                    preferredLocales = preferredLocales,
                    resolvedAuthorizationRequest = resolvedAuthorizationRequest,
                    responseEncryption = responseEncryption,
                    transactionData = transactionData.toPresentationTransactionData(transactionDataProfiles),
                ),
                credentialOptions = credentialOptions.map { it.toPresentationCredentialOption(query) },
                credentialRequirements = query.mobileRequirements(credentialRequirements),
            )
        )
    }
}

internal fun List<PresentationTransactionDataItem>.toPresentationTransactionData(
    profiles: List<TransactionDataProfile>,
): List<PresentationTransactionData> {
    val profilesByType = profiles.associateBy { it.type }
    return map { item ->
        val profile = profilesByType[item.type]
        PresentationTransactionData(
            type = item.type,
            displayName = profile?.displayName ?: item.type,
            credentialQueryIds = buildList { addAll(item.credentialQueryIds) },
            rawJson = item.rawJson.encodeJsonObject(),
            detailsJson = item.details.encodeJsonObject(),
        )
    }
}
