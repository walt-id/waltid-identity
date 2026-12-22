package id.walt.wallet2.data

import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant

/**
 * A credential stored in a wallet, wrapping the fully-parsed [id.walt.credentials.formats.DigitalCredential]
 * with wallet-assigned metadata.
 *
 * Using [id.walt.credentials.formats.DigitalCredential] directly avoids raw string handling and gives
 * callers access to typed format, issuer, subject, credentialData, and
 * selective-disclosure support without re-parsing.
 *
 * @constructor Preserve signed data, disclosures and holder binding together under a wallet-local ID.
 */
@Serializable
data class StoredCredential(
    /** Wallet-local storage identifier. It can differ from an issuer-supplied claim. */
    val id: String,
    /** Parsed credential. Preserve its exact signed representation and disclosures when persisting. */
    val credential: DigitalCredential,
    /** Optional human-readable label set by the user or derived from the credential. */
    val label: String? = null,
    /** When the credential was added to this wallet. */
    val addedAt: Instant? = null,
    /** Optional arbitrary metadata to store alongside the credential (e.g., issuer info, policy results). */
    val metadata: JsonObject? = null,
    /**
     * Durable holder-key binding for credentials whose presentation requires proof of possession.
     * The wallet revalidates this binding against the credential before every presentation.
     */
    val holderKeyBinding: HolderKeyBinding? = null,
) {
    /** Returns a metadata-only view of this credential (no raw encoded data). */
    fun toMetadata() = StoredCredentialMetadata(
        id = id,
        format = credential.format,
        issuer = credential.issuer,
        subject = credential.subject,
        label = label,
        addedAt = addedAt
    )
}

/**
 * Credential payload to persist alongside the other fields of this record. Preserves available
 * SD-JWT disclosures and otherwise uses the signed representation when present. A credential
 * without either falls back to its JSON data. Keep this value private.
 *
 * To read a supported signed format, pass this string to `CredentialParser.detectAndParse`.
 * Never reconstruct a signed credential from the claims used for display.
 */
val StoredCredential.serializedCredential: String
    get() = (credential as? SelectivelyDisclosableVerifiableCredential)?.signedWithDisclosures?.takeIf { it.isNotBlank() }
        ?: credential.signed?.takeIf { it.isNotBlank() }
        ?: credential.credentialData.toString()

// Include the exact disclosure set and holder, independent of editable labels and storage timestamps.
internal fun StoredCredential.boundContent() = serializedCredential to holderKeyBinding
