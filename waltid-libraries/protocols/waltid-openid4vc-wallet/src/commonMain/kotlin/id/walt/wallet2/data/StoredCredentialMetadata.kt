package id.walt.wallet2.data

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Metadata-only projection of a [StoredCredential] for list endpoints.
 * Omits claim values and signed bytes.
 *
 * @constructor Keep the ID and display fields from the same stored row.
 */
@Serializable
data class StoredCredentialMetadata(
    /** Wallet-local record ID. Scope it to the owning wallet and store. */
    val id: String,
    /** Credential format identifier, for example `dc+sd-jwt`. */
    val format: String,
    /** Issuer identifier when available. Displaying it does not establish trust. */
    val issuer: String? = null,
    /** Credential subject identifier, if available. Treat it as personal data. */
    val subject: String? = null,
    /** Optional display label. Labels can repeat or change. */
    val label: String? = null,
    /** Time the wallet stored this record, if known. */
    val addedAt: Instant? = null
)
