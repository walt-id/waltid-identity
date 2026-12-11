package id.walt.wallet2.handlers

import id.walt.crypto.keys.DirectSerializedKey
import io.ktor.http.Url
import kotlinx.serialization.json.JsonObject

/**
 * Offer and holder inputs known before a wallet chooses or accepts an OAuth grant.
 *
 * @constructor Supply an offer by value or reference, or an issuer with selected configurations for wallet-initiated authorization.
 */
data class WalletIssuanceOfferRequest(
    /** Credential offer URL, possibly containing a redeemable code. Leave absent for inline input. */
    override val offerUrl: Url? = null,
    /** Complete inline offer object. Leave absent when passing a URL. */
    override val offerJson: JsonObject? = null,
    /** Inline signing material for isolated operations. Stored holders must resolve to wallet keys. */
    val key: DirectSerializedKey? = null,
    /** Wallet signing key ID. Omit to use the request or wallet default. */
    val keyId: String? = null,
    /** Optional holder DID. A DID proof requires a verification method matching the selected key. */
    val did: String? = null,
    /** Extra token headers. Supply both client-attestation headers together and renew one-time proofs on retry. */
    val tokenRequestHeaders: Map<String, String> = emptyMap(),
    /** Issuer for wallet-initiated authorization. Leave both offer inputs absent in this mode. */
    val credentialIssuer: String? = null,
    /** Configuration IDs from the issuer metadata, before any narrowing by the token grant. */
    val credentialConfigurationIds: List<String>? = null,
    /** Optional host policy identifier. Pins all proofs to the selected key and requires revalidation on use. */
    val requiredKeyPolicy: String? = null,
) : CredentialOfferSource {
    init {
        if (credentialIssuer == null) checkOfferSource() else {
            require(offerUrl == null && offerJson == null)
            require(credentialIssuer.isNotBlank() && !credentialConfigurationIds.isNullOrEmpty())
        }
    }
}

internal fun WalletIssuanceSessionRequest.offerRequest() = WalletIssuanceOfferRequest(
    offerUrl, offerJson, key, keyId, did, tokenRequestHeaders, credentialIssuer, credentialConfigurationIds,
)
