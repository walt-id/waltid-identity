package id.walt.wallet2.mobile.presentation

import id.walt.wallet2.handlers.PresentationCredentialSelection as CorePresentationCredentialSelection
import id.walt.wallet2.handlers.PresentationDisclosureSelection as CorePresentationDisclosureSelection
import id.walt.wallet2.mobile.credentials.CredentialSummary

/**
 * Card and claim choices for review. Submit only the wallet-issued review after the holder confirms it.
 *
 * @constructor Copies the chosen credentials and any explicit claim choices for review against the retained
 * request.
 * @param credentials Credential options selected by the holder.
 * @param disclosures Optional claims to disclose. Null uses the request-matched defaults.
 * An explicit empty list selects no optional claims and must still satisfy a complete alternative.
 */
public class PresentationSelection(
    credentials: List<PresentationCredentialSelection>,
    disclosures: List<PresentationDisclosureSelection>? = null,
) {
    /** Selected credentials captured at construction. */
    public val credentials: List<PresentationCredentialSelection> = buildList { addAll(credentials) }

    /** Selected disclosures captured at construction, or null for the request-matched defaults. */
    public val disclosures: List<PresentationDisclosureSelection>? = disclosures?.let { buildList { addAll(it) } }

    internal fun coreCredentials(): List<CorePresentationCredentialSelection> =
        credentials.map { CorePresentationCredentialSelection(it.queryId, it.credentialId) }

    internal fun coreDisclosures(): List<CorePresentationDisclosureSelection>? =
        disclosures?.map { CorePresentationDisclosureSelection(it.queryId, it.credentialId, it.path) }
}

/**
 * A wallet credential matching one DCQL query and the disclosures available for that match.
 *
 * @constructor Pair a nonblank query ID with the matching card. The option copies the disclosure list and
 * defaults to single selection.
 */
public class PresentationCredentialOption(
    /** Matched credential query. */
    public val queryId: String,
    /** Card metadata for the match. Review the selection to see the effective claims. */
    public val credential: CredentialSummary,
    /** Whether the query accepts multiple credentials. */
    public val multiple: Boolean = false,
    disclosures: List<PresentationDisclosure> = emptyList(),
    disclosureChoices: List<List<String>> = emptyList(),
) {
    /** Claims available for review for this match. */
    public val disclosures: List<PresentationDisclosure> = buildList { addAll(disclosures) }

    /**
     * Complete alternatives of optional [PresentationDisclosure.path] tokens in verifier preference order.
     * Choose one inner list for this card. An empty inner list permits required disclosures alone.
     * An empty outer list means there are no grouped alternatives, as in Annex C.
     * Review the resulting claims before consent. A single token can also reveal other values.
     */
    public val disclosureChoices: List<List<String>> = buildList {
        disclosureChoices.forEach { add(buildList { addAll(it) }) }
    }

    /** Identifies this exact credential in its query. */
    public val selection: PresentationCredentialSelection
        get() = PresentationCredentialSelection(queryId, credential.id)

    init { require(queryId.isNotBlank()) { "A presentation credential option query ID must not be blank." } }

    /** Compares the matched credential and the review choices for its query. */
    override fun equals(other: Any?): Boolean = other is PresentationCredentialOption &&
        queryId == other.queryId && credential == other.credential && multiple == other.multiple &&
        disclosures == other.disclosures && disclosureChoices == other.disclosureChoices

    /** Hash of the query, credential and available review choices. */
    override fun hashCode(): Int {
        var result = queryId.hashCode()
        result = 31 * result + credential.hashCode()
        result = 31 * result + multiple.hashCode()
        result = 31 * result + disclosures.hashCode()
        return 31 * result + disclosureChoices.hashCode()
    }
}

/**
 * User-selected presentation credential option.
 *
 * @constructor Use the query ID and wallet-local credential ID from the same preview option.
 */
public data class PresentationCredentialSelection(
    /** DCQL credential query identifier from [PresentationCredentialOption.queryId]. */
    val queryId: String,
    /** Wallet-local credential identifier from [PresentationCredentialOption.credential]. */
    val credentialId: String,
)

/**
 * User-selected selectively disclosable claim for a selected presentation credential option.
 *
 * Apps should treat [path] as an opaque token returned by [PresentationDisclosure.path]
 * for the same preview. The wallet validates the token against the resolved presentation request
 * before submitting.
 *
 * @constructor Copy the path unchanged from the selected option in this preview, together with its query and
 * credential IDs.
 */
public data class PresentationDisclosureSelection(
    /** DCQL credential query identifier from [PresentationCredentialOption.queryId]. */
    val queryId: String,
    /** Wallet-local credential identifier from [PresentationCredentialOption.credential]. */
    val credentialId: String,
    /** Opaque disclosure path token from [PresentationDisclosure.path]. */
    val path: String,
)

/** How the matched request and credential determine inclusion of this claim. */
public enum class DisclosureDisposition {
    /** Unrequested cleartext included whenever the credential is presented. */
    AdditionalCleartext,
    /** A required requested claim carried in cleartext. */
    RequiredCleartext,
    /** An optional requested claim carried in cleartext. */
    OptionalCleartext,
    /** A required claim in a selectively disclosable format. */
    RequiredSelective,
    /** An optional selectively disclosable claim without an independent holder choice. */
    FixedSelective,
    /** An optional claim subject to [PresentationCredentialOption.disclosureChoices]. */
    Selectable;

    /** The credential supports selective disclosure for this claim, even if the request fixes it. */
    public val selectivelyDisclosable: Boolean get() = this == RequiredSelective || this == FixedSelective || this == Selectable
    /** Presenting the matched request includes this claim as required. */
    public val required: Boolean get() = this == RequiredCleartext || this == RequiredSelective
    /** The claim participates in a choice. Respect [PresentationCredentialOption.disclosureChoices]. */
    public val selectable: Boolean get() = this == Selectable
    /** The verifier requested this claim. Additional cleartext travels with the credential. */
    public val requested: Boolean get() = this != AdditionalCleartext
}

/**
 * A claim shown to the holder, with the inclusion rules for this particular request.
 *
 * @constructor Pair the opaque selection path with the claim value and inclusion rule. When [selectable] is true,
 * offer only combinations permitted by [PresentationCredentialOption.disclosureChoices].
 */
public data class PresentationDisclosure(
    /**
     * For OpenID4VP, pass this opaque selection key unchanged with the query and credential IDs.
     * Match it against [PresentationClaimLocation.sharedBy] to see the values it carries.
     * For Annex C this is a JSON array of two strings, the namespace and element identifier.
     */
    val path: String,
    /** Claim value encoded as JSON. */
    val valueJson: String,
    /** Whether this claim travels with the credential or participates in a selection. */
    val disposition: DisclosureDisposition,
    /** Optional human-readable claim name. */
    val name: String? = null,
    /** Optional formatted value for display. */
    val displayValue: String? = null,
    /**
     * For Annex C, whether the reader says it intends to retain this element. Null means no intent
     * was provided here. For OpenID4VP use [PresentationClaimLocation.intentToRetain] in the review.
     */
    val intentToRetain: Boolean? = null,
) {
    /** Whether the credential supports selective disclosure of this claim. */
    public val selectivelyDisclosable: Boolean get() = disposition.selectivelyDisclosable
    /** Whether satisfying the request requires this claim. */
    public val required: Boolean get() = disposition.required
    /** Whether this claim participates in a choice. Check [PresentationCredentialOption.disclosureChoices]. */
    public val selectable: Boolean get() = disposition.selectable
    /** Whether the verifier requested this claim. */
    public val requested: Boolean get() = disposition.requested
}

internal fun disclosureDisposition(selective: Boolean, required: Boolean, selectable: Boolean, requested: Boolean): DisclosureDisposition {
    require(requested || (!selective && !required && !selectable))
    require(!selectable || (selective && !required))
    return when {
        !requested -> DisclosureDisposition.AdditionalCleartext
        selectable -> DisclosureDisposition.Selectable
        selective && required -> DisclosureDisposition.RequiredSelective
        selective -> DisclosureDisposition.FixedSelective
        required -> DisclosureDisposition.RequiredCleartext
        else -> DisclosureDisposition.OptionalCleartext
    }
}
