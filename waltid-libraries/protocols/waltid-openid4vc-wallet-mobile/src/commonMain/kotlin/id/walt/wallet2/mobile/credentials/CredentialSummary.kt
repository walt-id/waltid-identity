package id.walt.wallet2.mobile.credentials

import id.walt.wallet2.data.WalletCredentialSummary

/**
 * A wallet-local list row. Use [display] for a card and [claimLabels] when opening its details.
 * Labels can repeat. Keep [id] with the originating wallet and use its presentation review for consent.
 * See [list and detail examples](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk#list-credentials-and-open-a-detail).
 *
 * @constructor Pair the wallet-local ID and format with any available card metadata. Omitted type metadata
 * defaults to an empty JSON object.
 */
public data class CredentialSummary(
    /** The identifier used to read or remove the stored credential. */
    public val id: String,
    /** The stored credential format identifier. */
    public val format: String,
    /** The issuer identifier, when available. */
    public val issuer: String? = null,
    /** The subject identifier, when available. */
    public val subject: String? = null,
    /** The display label stored with the credential, when available. */
    public val label: String? = null,
    /** The time the credential was added to the wallet, when available. */
    public val addedAt: String? = null,
    /** Short JSON hints. Look for `vct`, `docType` (also `doctype` or `doc_type`), `type` or `vc.type`. */
    public val typeMetadataJson: String = "{}",
    /**
     * Optional JSON with localized `issuerDisplay`, `credentialDisplay` and ordered `credentialClaims`.
     * Resolved SD-JWT type metadata can supply the latter two. Preserve custom fields when copying.
     */
    public val metadataJson: String? = null,
) {
    /**
     * Builds a card offline. Tries [preferredLocales] in order, shortening each language tag, then
     * an untagged entry, then the first entry. Missing or malformed hints fall back to the type,
     * stored label or format. Artwork remains untrusted and requires an app loading policy.
     */
    public fun display(preferredLocales: List<String> = emptyList()): CredentialCard = cardDisplay(preferredLocales)

    /**
     * Selects localized claim descriptions in metadata order using the same [preferredLocales] as [display].
     * Returns an empty list for missing, malformed or conflicting definitions and unknown formats.
     * Match full paths against actual values. A label alone cannot establish presence or disclosure.
     */
    public fun claimLabels(preferredLocales: List<String> = emptyList()): List<CredentialClaimLabel> =
        storedClaimLabels(preferredLocales)
}

internal fun WalletCredentialSummary.toSummary(): CredentialSummary =
    CredentialSummary(id, format, issuer, subject, label, addedAt, typeMetadataJson, metadataJson)
