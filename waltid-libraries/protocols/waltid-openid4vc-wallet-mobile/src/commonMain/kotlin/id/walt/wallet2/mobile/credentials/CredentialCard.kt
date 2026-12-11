package id.walt.wallet2.mobile.credentials

import id.walt.credentials.display.CredentialTitles
import id.walt.credentials.display.DisplayLocales
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.metadata.issuer.ClaimDescription
import id.walt.openid4vci.metadata.issuer.claimDescriptionConflicts
import id.walt.wallet2.mobile.presentation.MetadataDisplay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

/** Offline display hints selected by [CredentialSummary.display]. Keep the original row ID for selection. */
public class CredentialCard internal constructor(
    /** Localized name, humanized type, stored label or format, in that order. */
    public val title: String,
    /** Unverified issuer branding. Fall back to the row's issuer identifier if needed. */
    public val issuer: MetadataDisplay?,
    /** Suggested styling. Artwork links must have an HTTPS prefix. The SDK does not fetch them here. */
    public val credential: MetadataDisplay?,
)

/** An advertised claim description. Match the entire path to an actual value before showing its label. */
public class CredentialClaimLabel internal constructor(
    /** OpenID4VCI path as a JSON array. Preserve string keys, integer indexes or map keys, and null wildcards. */
    public val pathJson: String,
    /** Selected display name, or null when the host should supply a fallback. */
    public val name: String?,
    /** Whether the issuer advertised the claim as required, or null when unspecified. */
    public val mandatory: Boolean?,
)

private val metadataCodec = Json { ignoreUnknownKeys = true }

private fun CredentialSummary.metadata(): JsonObject? = try {
    metadataJson?.let { Json.parseToJsonElement(it) as? JsonObject }
} catch (_: IllegalArgumentException) {
    null
}

internal fun CredentialSummary.cardDisplay(locales: List<String>): CredentialCard {
    val metadata = metadata()
    val credential = metadata?.display("credentialDisplay", locales)
    return CredentialCard(
        CredentialTitles.fromPayload(format, typeMetadataJson, credential?.name, label),
        metadata?.display("issuerDisplay", locales),
        credential,
    )
}

private fun JsonObject.text(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonObject.artwork(): String? = text("uri")?.takeIf { it.startsWith("https://", ignoreCase = true) }

internal fun JsonObject?.displayObjects(key: String): List<JsonObject> = when (val value = this?.get(key)) {
    is JsonArray -> value.filterIsInstance<JsonObject>()
    is JsonObject -> listOf(value)
    else -> emptyList()
}

private fun JsonObject.display(key: String, locales: List<String>): MetadataDisplay? {
    val selected = DisplayLocales.select(displayObjects(key), locales) { it.text("locale") } ?: return null
    val logo = selected["logo"] as? JsonObject
    val image = (selected["background_image"] ?: selected["backgroundImage"]) as? JsonObject
    return MetadataDisplay(
        name = selected.text("name"),
        locale = selected.text("locale"),
        logoUri = logo?.artwork(),
        logoAltText = logo?.text("alt_text") ?: logo?.text("altText"),
        description = selected.text("description"),
        backgroundColor = selected.text("background_color") ?: selected.text("backgroundColor"),
        backgroundImageUri = image?.artwork(),
        textColor = selected.text("text_color") ?: selected.text("textColor"),
    )
}

internal fun CredentialSummary.storedClaimLabels(locales: List<String>): List<CredentialClaimLabel> {
    val credentialFormat = when (format) {
        "vc+sd-jwt" -> CredentialFormat.SD_JWT_VC
        else -> CredentialFormat.fromValue(format) ?: return emptyList()
    }
    val entries = metadata()?.get("credentialClaims") ?: return emptyList()
    val claims = try {
        metadataCodec.decodeFromJsonElement<List<ClaimDescription>>(entries)
    } catch (_: IllegalArgumentException) {
        return emptyList()
    }
    if (claims.claimDescriptionConflicts(credentialFormat).isNotEmpty()) return emptyList()
    return claims.map { claim ->
        val display = DisplayLocales.select(claim.display.orEmpty(), locales) { it.locale }
        CredentialClaimLabel(JsonArray(claim.path).toString(), display?.name, claim.mandatory)
    }
}
