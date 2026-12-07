package id.walt.wallet2.handlers

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * One mandatory DCQL credential set.
 *
 * @constructor Keep the order of alternatives and the query IDs that must travel together.
 */
data class PresentationCredentialRequirement(
    /** Complete alternatives. Satisfy at least one entire inner list in each mandatory set. */
    val options: List<List<String>>,
)

/**
 * One card available for a query. Inspect [disclosureChoices] and review effective claims before asking for approval.
 *
 * @constructor Describe a match. Constructing this value grants no right to use a card.
 */
data class PresentationCredentialOption(
    /** DCQL credential query ID. Pair it with the wallet credential ID. */
    val queryId: String,
    /** Wallet-local credential ID. The same credential can match several queries. */
    val credentialId: String,
    /** True when the holder may return several cards for this query. */
    val multiple: Boolean,
    /** Wire format of the matched credential. */
    val format: String,
    /** Issuer identifier from the card, when present. It carries no independent trust decision. */
    val issuer: String?,
    /** Subject recorded on the card. The outgoing response can include additional holder identification. */
    val subject: String?,
    /** Local card label, if one was assigned. */
    val label: String?,
    /** Full local card data, including values the holder can withhold. Use the reviewed claims to show what leaves. */
    val credentialData: JsonObject,
    /** Requested choices and unavoidable cleartext available for this match. */
    val disclosures: List<PresentationDisclosure>,
    /** Stored display or type metadata, if available. Treat embedded links as untrusted. */
    val metadata: JsonObject? = null,
)

/**
 * One preview control or value. Review the complete projection to see nested and additional data.
 *
 * @constructor Preserve the token, value and inclusion rules for the same matched card.
 */
data class PresentationDisclosure(
    /** Opaque token. Copy unchanged into [PresentationDisclosureSelection] and match it against reviewed control tokens. */
    val path: String,
    /** Optional label. Different paths can share the same name. */
    val name: String?,
    /** Preview value for this control. Selecting it can also reveal other values. */
    val value: JsonElement,
    /** Whether the format permits withholding the relevant element or disclosure. */
    val selectivelyDisclosable: Boolean,
    /**
     * True when the value is presented whatever the user selects: the query requires it, or the
     * disclosures it needs are already presented for a required claim.
     */
    val required: Boolean,
    /** Whether this token participates in a holder choice. Respect the complete alternatives in [disclosureChoices]. */
    val selectable: Boolean,
    /** False for unrequested clear-text data that the credential must also transmit. */
    val requested: Boolean = true,
)

/**
 * One validated transaction before the holder chooses its authorizing credential.
 *
 * @constructor Keep the decoded protocol object separate from the details rendered for this profile.
 */
data class PresentationTransactionDataItem(
    /** Registered transaction type identifier. */
    val type: String,
    /** Eligible queries. Exactly one selected card across these queries must authorize this item. */
    val credentialQueryIds: List<String>,
    /** Decoded object including protocol fields. Never re-encode this display value to derive the transaction hash. */
    val rawJson: JsonObject,
    /** Profile-specific instructions after removing the protocol fields. Show all material terms. */
    val details: JsonObject,
)

/**
 * One card chosen for a DCQL credential query.
 *
 * @constructor Copy both IDs from the same preview option.
 */
@Serializable
data class PresentationCredentialSelection(
    /** DCQL credential query ID. Pair it with the wallet credential ID. */
    val queryId: String,
    /** Wallet-local credential ID. The same credential can match several queries. */
    val credentialId: String,
)

/**
 * One disclosure choice on a selected card.
 *
 * @constructor Copy both IDs and the original token from the same preview option.
 */
@Serializable
data class PresentationDisclosureSelection(
    /** DCQL credential query ID. Pair it with the wallet credential ID. */
    val queryId: String,
    /** Wallet-local credential ID. The same credential can match several queries. */
    val credentialId: String,
    /** Opaque [PresentationDisclosure.path] token. Never substitute a label, source path or received array index. */
    val path: String,
)
