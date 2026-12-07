package id.walt.wallet2.mobile.presentation

import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Localized display metadata normalized from issuer, credential, or verifier protocol metadata.
 *
 * URI values are untrusted protocol input. Applications decide whether and how to load them and
 * must not treat display metadata as evidence of issuer or verifier trust.
 *
 * @constructor Supply any available localized text, colors and artwork references. All fields may be absent.
 */
@OptIn(ExperimentalObjCName::class)
public data class MetadataDisplay(
    /** Best localized human-readable name. */
    public val name: String? = null,
    /** BCP 47 language tag associated with the selected display entry. */
    public val locale: String? = null,
    /** Issuer- or verifier-provided logo URI. */
    public val logoUri: String? = null,
    /** Accessible alternative text for the logo. */
    public val logoAltText: String? = null,
    /** Human-readable credential description. */
    @ObjCName("descriptionText")
    public val description: String? = null,
    /** Suggested credential background color. */
    public val backgroundColor: String? = null,
    /** Suggested credential background image URI. */
    public val backgroundImageUri: String? = null,
    /** Suggested credential text color. */
    public val textColor: String? = null,
)

/**
 * Typed OpenID4VP verifier metadata needed by mobile presentation-review interfaces.
 *
 * These display values come from registration or the request. Neither source alone establishes permission to share.
 *
 * @constructor Keep optional display text and links alongside the request's separate authentication evidence.
 */
public data class VerifierMetadata(
    /** Best localized verifier name and logo. */
    public val display: MetadataDisplay?,
    /** Verifier information-page URI. */
    public val clientUri: String?,
    /** Verifier privacy-policy URI. */
    public val policyUri: String?,
    /** Verifier terms-of-service URI. */
    public val termsOfServiceUri: String?,
    /** True for wallet-configured client metadata. False for metadata supplied in the request. Check authentication separately. */
    public val fromRegistration: Boolean = false,
)

/**
 * Response-encryption state selected for an OpenID4VP presentation request.
 *
 * This metadata describes how the wallet will protect the authorization response. It does not
 * establish verifier trust and does not expose cryptographic key material.
 */
public sealed interface PresentationResponseEncryption {
    /** The reviewed request does not require an encrypted authorization response. */
    public data object NotRequired : PresentationResponseEncryption

    /**
     * The reviewed request requires an encrypted authorization response.
     *
     * @constructor Identify the selected verifier key by thumbprint even when the verifier omitted a key ID.
     * Keep both algorithms with the review.
     */
    public data class Required(
        /** JWE `alg` value selected by the protocol implementation. */
        val keyManagementAlgorithm: String,
        /** JWE `enc` value selected by the protocol implementation. */
        val contentEncryptionAlgorithm: String,
        /** Verifier-provided identifier of the selected encryption key. */
        val verifierKeyId: String?,
        /** RFC 7638 thumbprint of the selected verifier encryption key. */
        val verifierKeyThumbprint: String,
    ) : PresentationResponseEncryption
}

// Registration forbids inline metadata. Only those two sources can supply effective metadata,
// independently of whether the request was signed.
internal fun AuthorizationRequest.verifierMetadata(
    effective: ClientMetadata?,
    preferredLocales: List<String>,
): VerifierMetadata? = (effective ?: clientMetadata)?.toVerifierMetadata(
    preferredLocales, fromRegistration = clientMetadata == null,
)

internal fun ClientMetadata.toVerifierMetadata(
    preferredLocales: List<String>,
    fromRegistration: Boolean = false,
): VerifierMetadata {
    val name = selectLocalizedValue(clientName, clientNameI18n, preferredLocales)
    val logo = selectLocalizedValue(logoUri, logoUriI18n, preferredLocales)
    return VerifierMetadata(
        fromRegistration = fromRegistration,
        display = if (name.value == null && logo.value == null) {
            null
        } else {
            MetadataDisplay(
                name = name.value,
                locale = if (name.value != null) name.locale else logo.locale,
                logoUri = logo.value,
                logoAltText = null,
            )
        },
        clientUri = selectLocalizedValue(clientUri, clientUriI18n, preferredLocales).value,
        policyUri = selectLocalizedValue(policyUri, policyUriI18n, preferredLocales).value,
        termsOfServiceUri = selectLocalizedValue(tosUri, tosUriI18n, preferredLocales).value,
    )
}

internal fun ResponseEncryption.Metadata?.toPresentationResponseEncryption(): PresentationResponseEncryption =
    this?.let {
        PresentationResponseEncryption.Required(
            keyManagementAlgorithm = keyManagementAlgorithm,
            contentEncryptionAlgorithm = contentEncryptionAlgorithm,
            verifierKeyId = verifierKeyId,
            verifierKeyThumbprint = verifierKeyThumbprint,
        )
    } ?: PresentationResponseEncryption.NotRequired

private data class LocalizedValue(
    val locale: String?,
    val value: String?,
)

private fun selectLocalizedValue(
    base: String?,
    localized: Map<String, String>,
    preferredLocales: List<String>,
): LocalizedValue = buildList {
    base?.takeIf { it.isNotBlank() }?.let { add(LocalizedValue(locale = null, value = it)) }
    localized.forEach { (locale, value) ->
        value.takeIf { it.isNotBlank() }?.let { add(LocalizedValue(locale = locale, value = it)) }
    }
}.selectPreferred(preferredLocales) ?: LocalizedValue(locale = null, value = null)

private fun <T> List<T>?.selectPreferred(
    preferredLocales: List<String>,
    locale: (T) -> String?,
): T? {
    val entries = this.orEmpty()
    if (entries.isEmpty()) return null
    val preferences = preferredLocales.mapNotNull(::normalizeLocale).distinct()

    preferences.forEach { preferred ->
        localeLookupTags(preferred).forEach { candidate ->
            entries.firstOrNull { normalizeLocale(locale(it)) == candidate }?.let { return it }
        }
    }
    return entries.firstOrNull { locale(it).isNullOrBlank() } ?: entries.first()
}

private fun List<LocalizedValue>.selectPreferred(preferredLocales: List<String>): LocalizedValue? =
    selectPreferred(preferredLocales, LocalizedValue::locale)

private fun normalizeLocale(locale: String?): String? = locale
    ?.trim()
    ?.replace('_', '-')
    ?.lowercase()
    ?.takeIf { it.isNotEmpty() }

private fun localeLookupTags(locale: String): List<String> = buildList {
    val subtags = locale.split('-').filter(String::isNotEmpty).toMutableList()
    while (subtags.isNotEmpty()) {
        add(subtags.joinToString("-"))
        subtags.removeAt(subtags.lastIndex)
        if (subtags.lastOrNull()?.length == 1) subtags.removeAt(subtags.lastIndex)
    }
}
