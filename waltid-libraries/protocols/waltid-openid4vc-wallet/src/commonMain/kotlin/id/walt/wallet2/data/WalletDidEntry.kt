package id.walt.wallet2.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * A DID entry stored in a wallet's DID store.
 *
 * @constructor Pair the wallet lookup identifier with the document to retain.
 */
@Serializable
data class WalletDidEntry(
    /** Full decentralized identifier used as the store key. */
    val did: String,
    /** The DID document as a parsed JSON object. */
    val document: JsonObject,
)
