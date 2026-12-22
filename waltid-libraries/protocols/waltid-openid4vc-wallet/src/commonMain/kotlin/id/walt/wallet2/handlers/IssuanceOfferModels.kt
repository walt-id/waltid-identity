package id.walt.wallet2.handlers

import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import id.walt.openid4vci.offers.CredentialOffer
import id.walt.openid4vci.offers.TxCode
import id.walt.wallet2.handlers.WalletIssuanceHandler.resolveOffer
import id.waltid.openid4vci.wallet.metadata.OfferedCredentialResolver
import id.waltid.openid4vci.wallet.metadata.ResolvedCredentialIssuerMetadata
import io.ktor.http.Headers
import io.ktor.http.Url
import kotlin.jvm.JvmInline
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Common contract for request types that carry a credential offer, either as a URL
 * (openid-credential-offer://...) or as inline JSON. Exactly one must be non-null.
 *
 * Eliminates duplicated [offerUrl]/[offerJson] mutual-exclusivity checks and
 * [getEffectiveOfferString] across [ReceiveCredentialRequest], [ResolveOfferRequest],
 * and [GenerateAuthorizationUrlRequest].
 */
interface CredentialOfferSource {
    /** Optional offer URL. It can carry a redeemable grant or reference an external host. */
    val offerUrl: Url?
    /** Optional inline offer. Protect it as grant material. */
    val offerJson: JsonObject?

    /** Returns the URL or the complete inline JSON. Throws when a wallet-initiated request has neither. Keep the result private. */
    fun getEffectiveOfferString(): String =
        offerUrl?.toString() ?: offerJson?.toString() ?: error("No offer source available")
}

/**
 * Opaque identifier binding an issuance action to one reviewed credential-offer resolution.
 *
 * @constructor Restore a nonblank reference. Only a live preview in the owning wallet can authorize use.
 */
@Serializable
@JvmInline
value class IssuancePreviewHandle(
    /** Private process-local reference. Resolving it still requires the owning wallet. */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "Issuance preview handle must not be blank" }
    }

    /** Omits the private handle. */
    override fun toString(): String = "IssuancePreviewHandle(<redacted>)"
}

/**
 * Source for isolated [offer resolution](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html#section-4.1). Discovery can contact several hosts.
 *
 * @constructor Supply exactly one offer URL or inline object.
 */
@OptIn(ExperimentalVersionOverloading::class, kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class ResolveOfferRequest(
    /** Credential offer URL, possibly containing a redeemable code. Leave absent for inline input. */
    override val offerUrl: Url? = null,
    /** Complete inline offer object. Leave absent when passing a URL. */
    override val offerJson: JsonObject? = null,
    /** Include the discovered authorization server in the HTTP preview. */
    @IntroducedAt("2")
    @EncodeDefault(EncodeDefault.Mode.NEVER) val includeAuthorizationServerIssuer: Boolean = false,
) : CredentialOfferSource {
    init {
        checkOfferSource()
    }
}

/**
 * Resolved protocol details for isolated callers. Protect this result because it can contain a redeemable code.
 *
 * @constructor Collect the selected grant, offered configurations and discovered endpoints.
 */
@Serializable
data class ResolveOfferResult(
    /** Exact credential issuer identifier, including any tenant path. */
    val credentialIssuer: String,
    /** Configuration IDs from the issuer metadata, before any narrowing by the token grant. */
    val credentialConfigurationIds: List<String>,
    /** Selected OAuth grant identifier, when known. */
    val grantType: String?,
    /** Private grant embedded in the offer. Protect it like a single-use password. */
    val preAuthorizedCode: String? = null,
    /** Ask for a separate transaction code even when the offer supplied no input hints. */
    val txCodeRequired: Boolean,
    /** Credential Endpoint from the reviewed issuer metadata. */
    val credentialEndpoint: Url,
    /** Resolved configuration identifiers retained for the single-offer API. */
    val offeredCredentials: List<String>,
    /** Authorization server endpoint for redeeming the grant. */
    val tokenEndpoint: Url? = null,
    /** Advertised endpoint for obtaining a fresh proof nonce, when present. */
    val nonceEndpoint: Url? = null,
)

/**
 * A credential-offer preview and the opaque handle required to act on that review.
 *
 * @constructor Keep the review summary and its handle together until acceptance or discard.
 */
data class IssuancePreview(
    /** Wallet-bound reference for acceptance or explicit discard. */
    val handle: IssuancePreviewHandle,
    /** Resolved grant summary. Keep any included authorization code private. */
    val offer: ResolveOfferResult,
)

/**
 * Typed metadata for an offer retained between review and issuance.
 *
 * Unlike [ResolveOfferResult], this preview-only result is not serialized as a shared REST response.
 * It exposes the protocol models already resolved for the retained issuance snapshot so mobile
 * consumers can project them into platform-safe API models without parsing raw JSON or refetching.
 *
 * @constructor Pair the retained handle with the metadata and code prompts shown to the holder.
 */
data class WalletOfferPreviewResult(
    /** Wallet-bound reference for using this exact resolution. */
    val previewHandle: IssuancePreviewHandle,
    /** Resolved issuer metadata and its verification provenance. */
    val resolvedIssuerMetadata: ResolvedCredentialIssuerMetadata,
    /** Offered configurations resolved against the returned issuer metadata. */
    val offeredCredentials: List<OfferedCredentialResolver.ResolvedCredentialOffer>,
    /** Required transaction-code hints. Null means no separate code is requested. */
    val transactionCode: TxCode?,
)

/**
 * Stateless, richer variant of [ResolveOfferResult].
 *
 * Combines the app-facing [ResolveOfferResult] summary (grant type, endpoints, pre-authorized code,
 * transaction-code requirement) with the already-resolved protocol metadata so callers can render an
 * issuer/credential preview without a second resolution and without retaining a preview handle.
 *
 * Unlike [WalletOfferPreviewResult] this does not create or store a preview handle, so it is suited to
 * stateless "resolve for display" endpoints where issuance is completed by re-sending the offer.
 *
 * @constructor Collect the summary and resolved metadata for a stateless caller.
 */
@OptIn(ExperimentalVersionOverloading::class)
data class WalletOfferResolution(
    /** Resolved grant and endpoints. Protect any included pre-authorized code. */
    val summary: ResolveOfferResult,
    /** Resolved issuer metadata and its verification provenance. */
    val resolvedIssuerMetadata: ResolvedCredentialIssuerMetadata,
    /** Offered configurations resolved against the returned issuer metadata. */
    val offeredCredentials: List<OfferedCredentialResolver.ResolvedCredentialOffer>,
    /** Required transaction-code hints. Null means no separate code is requested. */
    val transactionCode: TxCode?,
    /** Authorization server discovered for this preview when requested. */
    @IntroducedAt("2") val authorizationServerIssuer: String? = null,
    /** Whether this server advertises issuer identification in its response. */
    @IntroducedAt("2") val authorizationResponseIssParameterSupported: Boolean = false,
)

/**
 * Complete credential-offer resolution retained between review and issuance.
 *
 * @property summary App-facing metadata derived from the resolution.
 * @property offer Exact parsed credential offer, including its grants.
 * @property resolvedIssuerMetadata Canonical issuer-metadata resolution used to validate the
 * offered configurations.
 * @property authorizationServerMetadata Authorization server metadata used for the token request.
 * @property offeredCredentials Offered configurations resolved against
 * [resolvedIssuerMetadata].metadata.
 */
internal class ResolvedIssuanceOffer(
    val source: ResolveOfferRequest,
    val grant: WalletIssuanceGrant,
    val summary: ResolveOfferResult,
    val offer: CredentialOffer,
    val resolvedIssuerMetadata: ResolvedCredentialIssuerMetadata,
    val authorizationServerMetadata: AuthorizationServerMetadata,
    val authorizationServerHeaders: Headers,
    val offeredCredentials: List<OfferedCredentialResolver.ResolvedCredentialOffer>,
) {
    val preAuthorizedGrant get() = offer.grants?.preAuthorizedCode?.takeIf { grant == WalletIssuanceGrant.PRE_AUTHORIZED_CODE }
}
