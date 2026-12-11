package id.walt.wallet2.mobile.digitalcredentials

import id.walt.wallet2.handlers.PreviewDcApiPresentationResult
import id.walt.wallet2.mobile.presentation.TransactionDataProfile
import id.walt.wallet2.mobile.presentation.toPresentationCredentialOption
import id.walt.wallet2.mobile.presentation.mobileRequirements
import id.walt.wallet2.mobile.presentation.toPresentationTransactionData

internal fun PreviewDcApiPresentationResult.toDigitalCredentialPreview(
    protocol: String,
    preferredLocales: List<String>,
    transactionDataProfiles: List<TransactionDataProfile>,
): DigitalCredentialPreview {
    val authorizationRequest = resolvedRequest.authorizationRequest
    val query = requireNotNull(authorizationRequest.dcqlQuery)
    return DigitalCredentialPreview(
        requestId = requestId,
        protocol = protocol,
        verifiedOrigin = resolvedRequest.origin,
        request = resolvedRequest.toDigitalCredentialRequestInfo(
            preferredLocales = preferredLocales,
            transactionData = transactionData.toPresentationTransactionData(transactionDataProfiles),
        ),
        credentialOptions = credentialOptions.map { it.toPresentationCredentialOption(query) },
        credentialRequirements = query.mobileRequirements(credentialRequirements),
        readerAuthentication = DigitalCredentialReaderAuthentication.NotApplicable,
    )
}
