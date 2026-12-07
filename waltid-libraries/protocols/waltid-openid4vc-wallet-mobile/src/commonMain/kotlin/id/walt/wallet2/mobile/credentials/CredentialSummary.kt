package id.walt.wallet2.mobile.credentials

import id.walt.wallet2.data.WalletCredentialSummary

/** Display metadata for a stored credential or a presentation choice. Use the review for consent. */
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
    /** JSON containing the format-specific type fields used to identify the card. */
    public val typeMetadataJson: String = "{}",
    /** Optional issuer or wallet display metadata encoded as JSON. */
    public val metadataJson: String? = null,
)

internal fun WalletCredentialSummary.toSummary(): CredentialSummary =
    CredentialSummary(id, format, issuer, subject, label, addedAt, typeMetadataJson, metadataJson)
