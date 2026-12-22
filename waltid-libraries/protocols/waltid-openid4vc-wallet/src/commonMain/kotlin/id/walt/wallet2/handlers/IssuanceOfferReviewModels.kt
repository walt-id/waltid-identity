package id.walt.wallet2.handlers

import id.walt.crypto.keys.DirectSerializedKey
import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import id.waltid.openid4vci.wallet.metadata.MetadataSignerTrustType
import io.ktor.http.Url
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject

/** Grant selected for a resolved issuance session. */
@Serializable
enum class WalletIssuanceGrant {
    /** The offer supplies the grant. Ask for a separate transaction code when requested. */
    PRE_AUTHORIZED_CODE,
    /** Open the browser only after approval. Route the callback to the same wallet and offer. */
    AUTHORIZATION_CODE,
}

/**
 * Typed transaction-code requirement from a pre-authorized offer.
 *
 * @constructor Represent a required code even when the issuer gives no input hints.
 */
@Serializable
data class WalletIssuanceTransactionCode(
    /** Default to numeric input when absent. Keep the code as text so leading zeros survive. */
    val inputMode: String?,
    /** Optional expected character count. */
    val length: Int?,
    /** Optional issuer instructions. Render as untrusted text. */
    val descriptionText: String?,
)

/**
 * Issuer identity and optional presentation hints. Show the issuer identifier alongside any branding.
 *
 * @constructor Keep the issuer identifier, selected display entry and metadata verification result together.
 */
@Serializable
data class WalletIssuanceIssuerPreview(
    /** Credential issuer identifier used for this offer. */
    val identifier: String,
    /** Optional display name supplied by the issuer. Fall back to the identifier. */
    val name: String?,
    /** Language tag of the selected issuer display entry, when supplied. */
    val locale: String?,
    /** Optional logo location. Loading remote artwork can reveal interest in this issuer. */
    val logoUri: String?,
    /** Issuer-supplied alternative text for the logo. */
    val logoAltText: String?,
    /** Whether the issuer metadata was unsigned or verified signed metadata. */
    val metadataProvenance: WalletIssuanceMetadataProvenance,
)

/** Verification provenance of issuer metadata retained by an issuance session. */
@Serializable
sealed interface WalletIssuanceMetadataProvenance {
    /** Metadata was received as an unsigned JSON document. */
    @Serializable
    data object Unsigned : WalletIssuanceMetadataProvenance

    /**
     * Metadata was received in a JWS verified by the configured trust resolver.
     *
     * @constructor Record the verified metadata and the signer relationship established by the configured resolver.
     */
    @Serializable
    data class Signed(
        /** Exact compact JWS returned by the issuer. */
        val compactJwt: String,
        /** JWS algorithm verified by the configured trust resolver. */
        val algorithm: String,
        /** Identifier of the trusted verification key, as reported by the trust resolver. */
        val keyId: String?,
        /** Authority relationship established by the trust resolver. */
        val trustType: MetadataSignerTrustType,
    ) : WalletIssuanceMetadataProvenance
}

/**
 * One offered credential configuration. Treat all display strings and artwork as issuer input.
 *
 * @constructor Associate the configuration and format with display hints for the review screen.
 */
@Serializable
data class WalletIssuanceCredentialPreview(
    /** Issuer metadata key used to select this configuration. */
    val configurationId: String,
    /** OpenID4VCI credential format identifier. */
    val format: String,
    /** Optional display name. Fall back to the configuration ID. */
    val name: String?,
    /** Optional issuer description. Render as plain text. */
    val descriptionText: String?,
    /** Optional logo location. Apply app policy before fetching it. */
    val logoUri: String?,
    /** Alternative text accompanying the logo, when supplied. */
    val logoAltText: String? = null,
    /** Suggested background color. Check readability before applying it. */
    val backgroundColor: String? = null,
    /** Optional background image location. Apply the same loading policy as for logos. */
    val backgroundImageUri: String? = null,
    /** Suggested foreground color. Preserve sufficient contrast. */
    val textColor: String? = null,
    /** SD-JWT VC type identifier when the configuration declares one. */
    val vct: String? = null,
    /** ISO mdoc document type when the configuration declares one. */
    val doctype: String? = null,
)

/**
 * Typed offer preview retained by the issuance session.
 *
 * @constructor Group the issuer and offered configurations with the steps the grant requires.
 */
@Serializable
data class WalletIssuanceOfferPreview(
    /** Grant selected for this session. */
    val grant: WalletIssuanceGrant,
    /** Issuer identifier, branding and metadata verification result. */
    val issuer: WalletIssuanceIssuerPreview,
    /** Offered configurations to review before acceptance. */
    val credentials: List<WalletIssuanceCredentialPreview>,
    /** A non-null value requires a separate code even if every input hint is absent. */
    val transactionCode: WalletIssuanceTransactionCode?,
)

/**
 * Non-secret PKCE metadata bound to an authorization-code session.
 *
 * @constructor Expose the challenge and method while the wallet retains the verifier.
 */
@Serializable
data class WalletIssuancePkceState(
    /** Challenge sent to the authorization server. */
    val codeChallenge: String,
    /** PKCE transformation used to derive the challenge. */
    val codeChallengeMethod: String,
)

/**
 * Browser request and callback binding for an authorization-code session.
 *
 * @constructor Return the browser destination and the values needed to route the reply.
 */
@Serializable
data class WalletIssuanceAuthorization(
    /** Complete browser URL. Open unchanged. Keep it out of logs and analytics. */
    val url: String,
    /** Exact OAuth state. Save the mapping to this wallet and session before opening the browser. */
    val state: String,
    /** Expected callback destination. Match its route before handing the full callback to the wallet. */
    val redirectUri: String,
    /** Challenge sent for this authorization. The verifier remains in the wallet. */
    val pkce: WalletIssuancePkceState,
    /** Whether the wallet submitted a pushed authorization request (PAR). */
    val pushedAuthorizationRequestUsed: Boolean,
    /** Expiry of the pushed request URI in Unix milliseconds, when known. This deadline applies to starting authorization. */
    val requestUriExpiresAtEpochMilliseconds: Long? = null,
)

/**
 * Public handle returned by [WalletIssuanceSessionService.start].
 *
 * @constructor Pair the local session handle with its review data.
 */
@Serializable
data class WalletIssuanceSession(
    /** Wallet-local offer ID. Save it before accepting the grant. */
    val id: String,
    /** Review data resolved for this session. */
    val offer: WalletIssuanceOfferPreview,
)

/**
 * Offer review with the issuer’s batch limit and localized display entries.
 *
 * @constructor Keep the same offer ID when displaying multiple configurations or requesting copies.
 */
@Serializable
data class WalletIssuanceBatchSession(
    /** Wallet-local offer ID shared by all selected configurations. */
    val id: String,
    /** Issuer, grant, transaction-code requirement and offered configurations. */
    val offer: WalletIssuanceOfferPreview,
    /** Issuer-advertised batch size when present. Check key availability and per-configuration limits before offering copies. */
    val batchSize: Int? = null,
    /** Ordered/localized display metadata by configuration ID, using the stored credential sidecar shape. */
    val credentialDisplayMetadata: Map<String, String> = emptyMap(),
)

/**
 * Input used to start either supported grant from one offer.
 *
 * @constructor Supply an offer URL, inline offer or issuer and configuration IDs for wallet-initiated issuance.
 */
@OptIn(ExperimentalVersionOverloading::class, ExperimentalSerializationApi::class)
@KeepGeneratedSerializer
@Serializable(with = WalletIssuanceSessionRequestSerializer::class)
data class WalletIssuanceSessionRequest(
    /** Offer link. Leave absent for inline or wallet-initiated requests. Treat the link as sensitive. */
    override val offerUrl: Url? = null,
    /** Inline credential offer. It can contain a single-use grant. Keep it out of logs. */
    override val offerJson: JsonObject? = null,
    /** Inline holder key for callers that supply their own key material. Prefer a stored key for durable wallet operations. */
    val key: DirectSerializedKey? = null,
    /** Local holder key identifier to resolve in this wallet. */
    val keyId: String? = null,
    /** Holder DID when the selected proof needs one. */
    val did: String? = null,
    /** OAuth client identifier for this deployment. Check issuer registration before relying on the default. */
    val clientId: String = "eudiw-abca",
    /** Registered browser return URI for authorization-code issuance. */
    val redirectUri: Url = Url("openid://"),
    /**
     * Manual token authentication; see [ReceiveCredentialRequest.tokenRequestHeaders]. Validated
     * before session creation. PAR authenticates independently; issuer refusals retain the session
     * outcome contract. A static manual PoP cannot be regenerated for automatic recovery.
     */
    val tokenRequestHeaders: Map<String, String> = emptyMap(),
    /** Credential issuer identifier for a wallet-initiated request without an offer. */
    val credentialIssuer: String? = null,
    /** Configuration identifiers requested from that issuer. */
    val credentialConfigurationIds: List<String>? = null,
    /** Original registration string for native redirects that [Url] rewrites. JSON callers use the existing redirectUri field. */
    @Transient
    @IntroducedAt("3")
    val rawRedirectUri: String? = null,
) : CredentialOfferSource {
    /** Retains the released constructor contract. */
    constructor(
        offerUrl: Url? = null,
        offerJson: JsonObject? = null,
        key: DirectSerializedKey? = null,
        keyId: String? = null,
        did: String? = null,
        clientId: String = "eudiw-abca",
        redirectUri: Url = Url("openid://"),
        tokenRequestHeaders: Map<String, String> = emptyMap(),
    ) : this(
        offerUrl, offerJson, key, keyId, did, clientId, redirectUri, tokenRequestHeaders, credentialIssuer = null,
        credentialConfigurationIds = null,
    )

    /** Retains the released copy contract and preserves the added fields. */
    fun copy(
        offerUrl: Url? = this.offerUrl,
        offerJson: JsonObject? = this.offerJson,
        key: DirectSerializedKey? = this.key,
        keyId: String? = this.keyId,
        did: String? = this.did,
        clientId: String = this.clientId,
        redirectUri: Url = this.redirectUri,
        tokenRequestHeaders: Map<String, String> = this.tokenRequestHeaders,
    ): WalletIssuanceSessionRequest = WalletIssuanceSessionRequest(
        offerUrl, offerJson, key, keyId, did, clientId, redirectUri, tokenRequestHeaders,
        credentialIssuer = this.credentialIssuer, credentialConfigurationIds = this.credentialConfigurationIds,
        rawRedirectUri = this.rawRedirectUri.takeIf { redirectUri == this.redirectUri },
    )

    init {
        if (credentialIssuer == null) checkOfferSource() else {
            require(offerUrl == null && offerJson == null)
            require(credentialIssuer.isNotBlank() && !credentialConfigurationIds.isNullOrEmpty())
        }
        require(clientId.isNotBlank()) { "clientId cannot be blank" }
    }

}

/**
 * Callback continuation supplied after the browser returns to the wallet.
 *
 * @constructor Supply the original offer session and the complete browser return.
 */
@Serializable
data class WalletIssuanceAuthorizationCallback(
    /** Local offer ID found using the saved state mapping. */
    val sessionId: String,
    /** Full callback including its query. Treat authorization codes and state as sensitive. */
    val callbackUri: String,
)

/**
 * Wallet-local retention policy for uncompleted issuance sessions.
 *
 * @constructor Set separate lifetimes for the initial offer review and the browser return.
 */
@Serializable
data class WalletIssuanceSessionPolicy(
    /** How long an unaccepted offer remains available for review. */
    val reviewTtl: Duration = 10.minutes,
    /** How long the wallet waits for the matching authorization response. */
    val authorizationCallbackTtl: Duration = 10.minutes,
)

/** Read-only context for a fresh signing decision after reopening the wallet. */
class WalletIssuanceSigningReview internal constructor(
    /** Original issuer and offer metadata for display. Only [remaining][WalletIssuanceSigningReview.remaining] will be requested. */
    val session: WalletIssuanceBatchSession,
    /** Granted targets still awaiting proof, in request order. */
    val remaining: List<PendingIssuanceTarget>,
)

/** One remaining credential request and the number of holder bindings accepted for it. */
class PendingIssuanceTarget internal constructor(
    /** Granted configuration and, when selected, the issuer dataset for this request. */
    val target: CredentialIssuanceTarget,
    /** Number of holder proofs still requested for this target. */
    val copies: Int,
)

/** Whether an issuance review can still be submitted and its holder choices edited. */
enum class WalletIssuanceReviewState { EDITABLE, ACCEPTED, UNAVAILABLE }

/** Integration between the session service and wallet adapters that prepare holder keys. */
@RequiresOptIn
@Retention(AnnotationRetention.BINARY)
annotation class WalletIssuanceIntegrationApi

/** The reviewed choice, before any new keys or proof DIDs are resolved. */
@WalletIssuanceIntegrationApi
@Serializable
sealed interface ReviewedCredentialSelection {
    @Serializable
    data class Existing(val selection: WalletCredentialSelection) : ReviewedCredentialSelection

    @Serializable
    data class NewKeys(
        val credentialConfigurationId: String,
        val credentialIdentifier: String?,
        val count: Int,
    ) : ReviewedCredentialSelection
}
