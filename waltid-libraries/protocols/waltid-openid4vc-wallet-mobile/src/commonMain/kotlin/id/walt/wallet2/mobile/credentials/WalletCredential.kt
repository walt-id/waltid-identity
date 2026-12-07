package id.walt.wallet2.mobile.credentials

import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.mobile.internal.encodeJsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Full credential for detail display. Use [CredentialSummary] for lists and presentation choices.
 *
 * The credential content is exposed as a JSON string so Kotlin, Swift, and other
 * consumers can decode it with native platform tools without depending on Kotlinx
 * JSON value types in the public mobile API.
 *
 * @constructor Supply the full credential JSON with its wallet-local ID and format. Treat the payload as
 * sensitive, even when display metadata is absent.
 */
public data class WalletCredential(
    /** Wallet-local ID for detail reads and removal. Keep it with the account that stores the credential. */
    public val id: String,
    /** Credential format identifier, for example `jwt_vc_json`, `dc+sd-jwt` or `mso_mdoc`. */
    public val format: String,
    /** Parsed credential data encoded as JSON for display. Keep these claims out of logs. */
    public val credentialDataJson: String,
    /** Issuer identifier extracted from the credential when available. */
    public val issuer: String? = null,
    /** Subject identifier extracted from the credential when available. */
    public val subject: String? = null,
    /** Optional display label stored with the credential. */
    public val label: String? = null,
    /** ISO-8601 timestamp string for when the credential was added, when known. */
    public val addedAt: String? = null,
    /** Optional arbitrary metadata stored alongside the credential as JSON. */
    public val metadataJson: String? = null,
)

internal fun StoredCredential.toWalletCredential(): WalletCredential {
    val meta = toMetadata()
    return WalletCredential(id = meta.id, format = meta.format, issuer = meta.issuer,
        subject = meta.subject, label = meta.label, addedAt = meta.addedAt?.toString(),
        credentialDataJson = credential.credentialData.encodeJsonObject(),
        metadataJson = metadata?.let { Json.encodeToString(JsonObject.serializer(), it) })
}
