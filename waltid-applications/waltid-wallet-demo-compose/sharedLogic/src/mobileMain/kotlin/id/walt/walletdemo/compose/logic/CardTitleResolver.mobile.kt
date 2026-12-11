package id.walt.walletdemo.compose.logic

import id.walt.credentials.display.CredentialTitles
import id.walt.wallet2.mobile.credentials.CredentialSummary as SdkSummary

internal actual fun resolveCardTitle(
    format: String,
    credentialDataJson: String?,
    displayName: String?,
    fallback: String,
): String = CredentialTitles.fromPayload(
    format = format,
    credentialDataJson = credentialDataJson,
    displayName = displayName,
    fallback = fallback,
)

actual fun CredentialSummary.toCardDisplayData(preferredLocales: List<String>): CredentialCardDisplayData {
    val card = SdkSummary(id, format, label = label, typeMetadataJson = content.json ?: "{}", metadataJson = metadataJson)
        .display(preferredLocales)
    return cardDisplayData(this, card.issuer?.toDemoMetadataDisplay(), card.credential?.toDemoMetadataDisplay(), card.title)
}
