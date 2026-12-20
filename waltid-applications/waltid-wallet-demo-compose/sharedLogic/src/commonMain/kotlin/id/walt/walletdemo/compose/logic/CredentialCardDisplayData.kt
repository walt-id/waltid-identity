package id.walt.walletdemo.compose.logic

/** Only the metadata actually displayed by credential cards and their issuer overview. */
data class CredentialCardDisplayData(
    val id: String,
    val title: String,
    val issuer: String,
    val backgroundColor: String? = null,
    val backgroundImageUri: String? = null,
    val textColor: String? = null,
    val logoUri: String? = null,
    val logoAltText: String? = null,
)

/** Card art does not require normalized claim groups or decoded claim images. */
expect fun CredentialSummary.toCardDisplayData(
    preferredLocales: List<String> = platformPreferredLocales(),
): CredentialCardDisplayData

fun CredentialDetails.toCardDisplayData(): CredentialCardDisplayData =
    cardDisplayData(summary, issuerDisplay, credentialDisplay)

internal fun cardDisplayData(
    summary: CredentialSummary,
    issuerDisplay: WalletDemoMetadataDisplay?,
    credentialDisplay: WalletDemoMetadataDisplay?,
    title: String = resolveCardTitle(summary.format, summary.content.json, credentialDisplay?.name, summary.label),
): CredentialCardDisplayData = CredentialCardDisplayData(
    id = summary.id,
    title = title,
    issuer = issuerDisplay?.name?.takeIf { it.isNotBlank() }
        ?: summary.issuer?.takeIf { it.isNotBlank() }
        ?: CredentialDisplayText.Unknown,
    backgroundColor = credentialDisplay?.backgroundColor,
    backgroundImageUri = credentialDisplay?.backgroundImageUri,
    textColor = credentialDisplay?.textColor,
    logoUri = credentialDisplay?.logoUri,
    logoAltText = credentialDisplay?.logoAltText,
)
