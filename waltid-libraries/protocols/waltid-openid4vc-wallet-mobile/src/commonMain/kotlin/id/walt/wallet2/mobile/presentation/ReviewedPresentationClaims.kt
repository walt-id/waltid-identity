package id.walt.wallet2.mobile.presentation

import id.waltid.openid4vp.wallet.presentation.SelfIssuedIdTokenSubject

/**
 * Effective claims for a selection, prepared without signing or consuming the retained request.
 *
 * @constructor Include each credential's effective disclosure and the additional ID token subject when the
 * response carries one.
 */
public data class ReviewedPresentationClaims(
    /** Effective claim contributions, kept separate for each query and credential. */
    val credentials: List<PresentationCredentialClaims>,
    /**
     * Additional identity sent in a Self-Issued ID Token for a combined `vp_token id_token` request. Show the
     * subject and its key information alongside the credentials before asking for consent. Null when the
     * response carries only the presentation.
     */
    val idTokenSubject: SelfIssuedIdTokenSubject? = null,
)

/**
 * One query's credential contribution; received array indexes are not stored control paths.
 *
 * @constructor Group the values a verifier will receive for one query and wallet credential, including any
 * fields carried automatically.
 */
public data class PresentationCredentialClaims(
    /** Identifier of the DCQL credential query fulfilled by this contribution. */
    val queryId: String,
    /** Identifier of the stored credential supplying this contribution. */
    val credentialId: String,
    /** Credential format identifier used by the presenter. */
    val format: String,
    /**
     * JSON object containing the effective credential claims carried by this contribution, before holder signing
     * and response transport, including unavoidable extra values. Locations marked
     * [PresentationClaimLocation.isBinary] identify base64url strings.
     */
    val claimsJson: String,
    /** Whether the presenter sends the credential in full rather than selectively disclosing its claims. */
    val wholeCredential: Boolean,
    /**
     * Mappings from stored claim identities to positions in [claimsJson][PresentationCredentialClaims.claimsJson], with the selection information needed
     * to explain why each value is shared.
     */
    val locations: List<PresentationClaimLocation>,
) {
    /** Omits claim values, paths and identifiers from diagnostic output. */
    override fun toString(): String = "PresentationCredentialClaims(<redacted>)"
}

/**
 * Claim provenance preserving object keys, numeric indexes and compacted received positions.
 *
 * @constructor Keep the original and received paths together. Use [sharedBy] to relate displayed values to the
 * holder's disclosure choices.
 */
public data class PresentationClaimLocation(
    /**
     * JSON array locating the stored claim for metadata lookup. Strings denote object keys and integers denote
     * original array indexes.
     */
    val sourcePathJson: String,
    /**
     * JSON array locating the value in the contribution's effective claims. Its indexes can differ from the
     * source when undisclosed array elements are omitted.
     */
    val receivedPathJson: String,
    /**
     * Original SDK claim-selection keys whose disclosures or selected elements carry this value. These are
     * selection identifiers, not received claim paths.
     */
    val sharedBy: List<String>,
    /**
     * Whether the value is clear text outside any selectively disclosed ancestor, or belongs to a credential
     * that is shared in full.
     */
    val alwaysCarried: Boolean,
    /**
     * Whether the value is an mdoc CBOR byte string. Its review JSON value is unpadded base64url and the
     * location has no per-byte child paths.
     */
    val isBinary: Boolean = false,
    /**
     * Verifier's stated intention to retain this mdoc element. Nested values inherit the element's intention.
     * Show an explicit true or false as the verifier's statement. Null means no statement applies. See
     * [OpenID4VP, Appendix
     * B.2.4](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#appendix-B.2.4).
     */
    val intentToRetain: Boolean? = null,
)
