package id.walt.wallet2.handlers

import id.walt.errors.ClientFacingError
import id.walt.errors.ClientRequestException
import id.walt.errors.HttpStatusError
import io.ktor.http.Url
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject

/**
 * Single-configuration browser request for a caller managing its own redirect and token exchange.
 *
 * @constructor Supply one offer source and the registered client settings.
 */
@OptIn(ExperimentalVersionOverloading::class, ExperimentalSerializationApi::class)
@KeepGeneratedSerializer
@Serializable(with = GenerateAuthorizationUrlRequestSerializer::class)
data class GenerateAuthorizationUrlRequest(
    /** Credential offer URL, possibly containing a redeemable code. Leave absent for inline input. */
    override val offerUrl: Url? = null,
    /** Complete inline offer object. Leave absent when passing a URL. */
    override val offerJson: JsonObject? = null,
    /** Wallet OAuth client ID for this authorization server. Use the deployment's registration. */
    val clientId: String = Wallet2DefaultClientId,
    /** Exact return URI registered for this client. Keep the original spelling through token exchange. */
    val redirectUri: Url = Url("openid://"),
    /** Wallet2 requires S256 PKCE on every browser launch. Passing false fails before discovery. */
    val usePkce: Boolean = true,
    /**
     * Request the credential by OAuth `scope` instead of `authorization_details`.
     *
     * Wallet2 sends a single selector for interoperability. The default names the configuration
     * directly. Scope requires a published configuration scope. Under OpenID4VCI §5.1.2 distinct
     * requests are interpreted separately and details take precedence for the same credential type.
     */
    val useScope: Boolean = false,
    /** Bind required PAR to the wallet signing key when it supports an advertised DPoP algorithm. */
    @IntroducedAt("2")
    val useDpop: Boolean = false,
    /** Original registration string for native redirects that [Url] rewrites. JSON callers use the existing redirectUri field. */
    @Transient
    @IntroducedAt("3")
    val rawRedirectUri: String? = null,
    /** Return the authorization server bound to this browser transaction. */
    @IntroducedAt("4")
    @EncodeDefault(EncodeDefault.Mode.NEVER) val includeAuthorizationServerIssuer: Boolean = false,
) : CredentialOfferSource {
    init {
        checkOfferSource()
    }
}

/**
 * Isolated browser handoff. Save state and verifier securely before opening the URL.
 *
 * @constructor Keep the request, selected configuration and callback secrets together.
 */
@OptIn(ExperimentalVersionOverloading::class, ExperimentalSerializationApi::class)
@Serializable
data class GenerateAuthorizationUrlResult(
    /** Open this private request in the system browser after persisting callback correlation. */
    val authorizationUrl: Url,
    /** Opaque correlation value. Require an exact match on the original registered redirect. */
    val state: String,
    /** Private PKCE verifier from launch. Required to complete through the same wallet. */
    val codeVerifier: String? = null,
    /** Issuer metadata key identifying the credential configuration. */
    val credentialConfigurationId: String,
    /** Original issuer identifier for discovery, including any tenant path. */
    val credentialIssuerBaseUrl: String,
    /** Advertised endpoint for obtaining a fresh proof nonce, when present. */
    val nonceEndpoint: Url? = null,
    /** Exact authorization server issuer selected when generating this URL, if requested. */
    @IntroducedAt("2")
    @EncodeDefault(EncodeDefault.Mode.NEVER) val authorizationServerIssuer: String? = null,
    /** Whether the selected server advertises issuer identification on callbacks. */
    @IntroducedAt("2")
    @EncodeDefault(EncodeDefault.Mode.NEVER) val authorizationResponseIssParameterSupported: Boolean = false,
)

/**
 * Isolated [browser authorization](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html#section-5) for selected configurations. The caller owns callback checks and PKCE storage.
 *
 * @constructor Supply one offer source, or an issuer and distinct configuration IDs.
 */
@OptIn(ExperimentalVersionOverloading::class, ExperimentalSerializationApi::class)
@KeepGeneratedSerializer
@Serializable(with = GenerateBatchAuthorizationUrlRequestSerializer::class)
data class GenerateBatchAuthorizationUrlRequest(
    /** Wallet-initiated issuance without an offer. Mutually exclusive with offerUrl/offerJson. */
    val credentialIssuer: String? = null,
    /** Distinct selections. Required for wallet-initiated authorization. Omit with an offer to select its configurations. */
    val credentialConfigurationIds: List<String>? = null,
    /** Credential offer URL, possibly containing a redeemable code. Leave absent for inline input. */
    override val offerUrl: Url? = null,
    /** Complete inline offer object. Leave absent when passing a URL. */
    override val offerJson: JsonObject? = null,
    /** Wallet OAuth client ID for this authorization server. Use the deployment's registration. */
    val clientId: String = Wallet2DefaultClientId,
    /** Exact return URI registered for this client. Keep the original spelling through token exchange. */
    val redirectUri: Url = Url("openid://"),
    /** Wallet2 requires S256 PKCE on every browser launch. Passing false fails before discovery. */
    val usePkce: Boolean = true,
    /** Bind required PAR to the wallet signing key when it supports an advertised DPoP algorithm. */
    @IntroducedAt("2")
    val useDpop: Boolean = false,
    /** Original registration string for native redirects that [Url] rewrites. JSON callers use the existing redirectUri field. */
    @Transient
    @IntroducedAt("3")
    val rawRedirectUri: String? = null,
    /** Return the authorization server bound to this browser transaction. */
    @IntroducedAt("4")
    @EncodeDefault(EncodeDefault.Mode.NEVER) val includeAuthorizationServerIssuer: Boolean = false,
) : CredentialOfferSource {
    init {
        require(credentialConfigurationIds == null || (credentialConfigurationIds.isNotEmpty() &&
                credentialConfigurationIds.all(String::isNotBlank) &&
                credentialConfigurationIds.distinct().size == credentialConfigurationIds.size)) {
            "Select non-empty, distinct credential configuration IDs"
        }
        if (credentialIssuer == null) checkOfferSource() else {
            require(offerUrl == null && offerJson == null)
            require(credentialIssuer.isNotBlank() && !credentialConfigurationIds.isNullOrEmpty())
        }
    }
}

/**
 * Browser handoff for several requested configurations. The eventual token can narrow the grant.
 *
 * @constructor Keep the protected callback state with the exact configuration selection.
 */
@OptIn(ExperimentalVersionOverloading::class, ExperimentalSerializationApi::class)
@Serializable
data class GenerateBatchAuthorizationUrlResult(
    /** Open this private request in the system browser after persisting callback correlation. */
    val authorizationUrl: Url,
    /** Opaque correlation value. Require an exact match on the original registered redirect. */
    val state: String,
    /** Private PKCE verifier from launch. Required to complete through the same wallet. */
    val codeVerifier: String? = null,
    /** Configuration IDs from the issuer metadata, before any narrowing by the token grant. */
    val credentialConfigurationIds: List<String>,
    /** Original issuer identifier for discovery, including any tenant path. */
    val credentialIssuerBaseUrl: String,
    /** Advertised endpoint for obtaining a fresh proof nonce, when present. */
    val nonceEndpoint: Url? = null,
    /** Exact authorization server issuer selected when generating this URL, if requested. */
    @IntroducedAt("2")
    @EncodeDefault(EncodeDefault.Mode.NEVER) val authorizationServerIssuer: String? = null,
    /** Whether the selected server advertises issuer identification on callbacks. */
    @IntroducedAt("2")
    @EncodeDefault(EncodeDefault.Mode.NEVER) val authorizationResponseIssParameterSupported: Boolean = false,
) {
    init {
        require(credentialConfigurationIds.isNotEmpty() && credentialConfigurationIds.all(String::isNotBlank) &&
                credentialConfigurationIds.distinct().size == credentialConfigurationIds.size)
    }
}

/**
 * Inputs for an isolated [token exchange](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html#section-6). Validate the browser return before constructing this request.
 *
 * @constructor Use the one-time code, original verifier and the same client registration as the browser request.
 */
@OptIn(ExperimentalVersionOverloading::class, ExperimentalSerializationApi::class)
@KeepGeneratedSerializer
@Serializable(with = ExchangeCodeRequestSerializer::class)
data class ExchangeCodeRequest(
    /** One-time code from the checked authorization response. Never log or blindly replay it. */
    val code: String,
    /** Original credential issuer. The wallet uses the server and token endpoint saved at launch. */
    val credentialIssuerBaseUrl: String,
    /** Private PKCE verifier from launch. Required to complete through the same wallet. */
    val codeVerifier: String? = null,
    /** Wallet OAuth client ID for this authorization server. Use the deployment's registration. */
    val clientId: String = Wallet2DefaultClientId,
    /** Exact return URI registered for this client. Keep the original spelling through token exchange. */
    val redirectUri: Url = Url("openid://"),
    /** Manual client authentication; see [ReceiveCredentialRequest.tokenRequestHeaders]. */
    val tokenRequestHeaders: Map<String, String> = emptyMap(),
    /** Original registration string for native redirects that [Url] rewrites. JSON callers use the existing redirectUri field. */
    @Transient
    @IntroducedAt("3")
    val rawRedirectUri: String? = null,
)

/**
 * No usable signing key is available. Supply a key or configure a wallet signing key before retrying.
 *
 * @constructor Describe the missing key without including private key material.
 */
class WalletSigningKeyUnavailableException(message: String) : ClientRequestException(message)

/**
 * Thrown when an issuer's only token authentication method is a wallet instance attestation
 * and this wallet has no provider that can obtain one.
 *
 * A pre-authorized grant the issuer allows anonymously does not throw. That grant can be
 * redeemed without a wallet instance attestation.
 *
 * @constructor Report the missing wallet-instance provider without including grant or attestation secrets.
 */
public class WalletInstanceAttestationRequiredException(
    message: String = "This issuer requires a wallet instance attestation, and no wallet provider is configured",
) : IllegalStateException(message), HttpStatusError, ClientFacingError {
    override val status: Int get() = 400
}
