package id.walt.wallet2.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Lightweight metadata about a key; does not expose private key material.
 *
 * @constructor Describe one key as reported by its provider. Omit unavailable optional metadata.
 */
@Serializable
data class WalletKeyInfo(
    /** Identifier used to look up the key in this store. */
    val keyId: String,
    /** Key type reported by the provider. */
    val keyType: String,
    /** Advertised algorithm, if known. Check actual usage support before signing. */
    val algorithm: String? = null,
    /** Public JSON Web Key when the provider can expose it. Exclude private parameters. */
    val publicJwk: JsonObject? = null,
)
