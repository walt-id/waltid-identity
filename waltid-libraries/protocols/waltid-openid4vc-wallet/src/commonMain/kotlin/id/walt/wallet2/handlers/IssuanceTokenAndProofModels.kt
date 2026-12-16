@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.handlers

import id.walt.crypto.keys.DirectSerializedKey
import id.walt.openid4vci.proofs.Proofs
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import io.ktor.http.Url
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Isolated redemption of a [pre-authorized code](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html#section-6.1). Treat the code and any client authentication headers as secrets.
 *
 * @constructor Supply the server endpoint and grant from the same offer. Preserve a separately entered transaction code as text.
 */
@OptIn(ExperimentalVersionOverloading::class)
@Serializable
data class RequestTokenRequest(
    /** Authorization server endpoint for redeeming the grant. */
    val tokenEndpoint: Url,
    /** Private grant embedded in the offer. Protect it like a single-use password. */
    val preAuthorizedCode: String,
    /** Exact credential issuer identifier, including any tenant path. */
    val credentialIssuer: String? = null,
    /** Separate holder-entered transaction code. Preserve leading zeros and omit when unrequested. */
    val txCode: String? = null,
    /** Wallet OAuth client ID for this authorization server. Use the deployment's registration. */
    val clientId: String = Wallet2DefaultClientId,
    /** Return URI in the client configuration. This grant requires no browser return. */
    val redirectUri: Url = Url("openid://"),
    /** Manual client authentication; see [ReceiveCredentialRequest.tokenRequestHeaders]. */
    val tokenRequestHeaders: Map<String, String> = emptyMap(),
    /** Omit client identification for a server that permits anonymous pre-authorized access. */
    val anonymousPreAuthorizedCode: Boolean = false,
    /** Select configurations and let metadata determine the authorization parameters. */
    val credentialConfigurationIds: List<String>? = null,
    /**
     * Explicit details, mutually exclusive with scope or automatic selection.
     * Supply [credentialIssuer][RequestTokenRequest.credentialIssuer] for discovery and issuer
     * location checks. Without issuer context, supply all required locations explicitly.
     * The token endpoint does not identify a credential issuer.
     */
    val authorizationDetails: List<AuthorizationDetail>? = null,
    /** Explicit OAuth scope for the token request. Use only one selection mechanism. */
    val scope: String? = null,
    /**
     * Exact authorization server issuer selected by the caller. Requires `credentialIssuer`.
     * This narrows discovery and never serves as evidence of a previous wallet review.
     */
    @IntroducedAt("2")
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val authorizationServerIssuer: String? = null,
) {
    /** Retains the released constructor contract. */
    constructor(
        tokenEndpoint: Url,
        preAuthorizedCode: String,
        credentialIssuer: String? = null,
        txCode: String? = null,
        clientId: String = Wallet2DefaultClientId,
        redirectUri: Url = Url("openid://"),
        tokenRequestHeaders: Map<String, String> = emptyMap(),
        anonymousPreAuthorizedCode: Boolean = false,
    ) : this(
        tokenEndpoint, preAuthorizedCode, credentialIssuer, txCode, clientId, redirectUri, tokenRequestHeaders,
        anonymousPreAuthorizedCode, credentialConfigurationIds = null, authorizationDetails = null, scope = null,
    )

    /** Retains the released copy contract and preserves the added fields. */
    fun copy(
        tokenEndpoint: Url = this.tokenEndpoint,
        preAuthorizedCode: String = this.preAuthorizedCode,
        credentialIssuer: String? = this.credentialIssuer,
        txCode: String? = this.txCode,
        clientId: String = this.clientId,
        redirectUri: Url = this.redirectUri,
        tokenRequestHeaders: Map<String, String> = this.tokenRequestHeaders,
        anonymousPreAuthorizedCode: Boolean = this.anonymousPreAuthorizedCode,
    ): RequestTokenRequest = RequestTokenRequest(
        tokenEndpoint, preAuthorizedCode, credentialIssuer, txCode, clientId, redirectUri, tokenRequestHeaders,
        anonymousPreAuthorizedCode, credentialConfigurationIds = this.credentialConfigurationIds,
        authorizationDetails = this.authorizationDetails, scope = this.scope,
        authorizationServerIssuer = this.authorizationServerIssuer,
    )

    init {
        if (authorizationServerIssuer != null && (authorizationServerIssuer.isBlank() || credentialIssuer.isNullOrBlank())) {
            throw id.walt.errors.ClientRequestException("Supply both credentialIssuer and authorizationServerIssuer for a selected server")
        }
        require(authorizationDetails == null || scope == null) { "Use authorizationDetails or scope, not both" }
        if (credentialConfigurationIds != null) {
            require(credentialConfigurationIds.isNotEmpty() && !credentialIssuer.isNullOrBlank()) {
                "Automatic token authorization requires credentialIssuer and selected configurations"
            }
            require(authorizationDetails == null && scope == null) {
                "Do not combine selected configurations with explicit authorization parameters"
            }
        }
    }
}

/**
 * Released token result; its successful serialized shape is fixed.
 *
 * @constructor Keep the access token and any lifetime and sender constraints together.
 */
@Serializable
data class RequestTokenResult(
    /** Private authorization token. Use it only at the corresponding issuer endpoints. */
    val accessToken: String,
    /** Access-token lifetime in seconds from issuance, when supplied. */
    val expiresIn: Long? = null,
    /** OAuth token_type. Preserve it when presenting the token (RFC 9449 Section 7.1). */
    val tokenType: String? = null,
) {
    /** Omits the private access token. */
    override fun toString(): String =
        "RequestTokenResult(accessToken=<redacted>, expiresIn=$expiresIn, tokenType=$tokenType)"
}

/**
 * Token plus the authorization server's granted configurations, datasets and scopes.
 *
 * @constructor Retain the server's granted scope and dataset identifiers with the protected token.
 */
@Serializable
data class RequestTokenDetailedResult(
    /** Private authorization token. Use it only at the corresponding issuer endpoints. */
    val accessToken: String,
    /** Access-token lifetime in seconds from issuance, when supplied. */
    val expiresIn: Long? = null,
    /** Authorization scheme returned by the server. A DPoP token requires its original sender key. */
    val tokenType: String? = null,
    /** Granted authorization details, including any issuer dataset IDs. */
    val authorizationDetails: List<AuthorizationDetail>? = null,
    /** Granted OAuth scope, including the requested scope when the server omits an unchanged value. */
    val scope: String? = null,
) {
    internal fun toReleasedResult(): RequestTokenResult = RequestTokenResult(accessToken, expiresIn, tokenType)

    /** Omits the private access token. */
    override fun toString(): String =
        "RequestTokenDetailedResult(accessToken=<redacted>, expiresIn=$expiresIn, tokenType=$tokenType)"
}

/**
 * Discovery input for the [Nonce Endpoint](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html#section-7).
 *
 * @constructor Pass the exact credential issuer identifier, including its tenant path.
 */
@Serializable
data class RequestNonceRequest(
    /** Exact credential issuer identifier, including any tenant path. */
    val credentialIssuer: Url,
)

/**
 * Optional challenge for the next proof. A replacement nonce requires a fresh signature.
 *
 * @constructor Carry the issuer nonce when available.
 */
@Serializable
data class RequestNonceResult(
    /** Issuer challenge to include in the next proof, or null when unavailable. */
    val nonce: String?,
) {
    /** Omits the issuer challenge. */
    override fun toString(): String = "RequestNonceResult(nonce=<redacted>)"
}

/**
 * Isolated proof for one key. Use [SignProofsRequest] for distinct holder keys.
 *
 * @constructor Select a signing key and the exact issuer configuration that constrains the proof.
 */
@Serializable
data class SignProofRequest(
    /** Credential issuer identifier used for discovery and the proof audience. */
    val issuerUrl: Url,
    /**
     * Credential configuration id whose `proof_types_supported` constrains the proof algorithm.
     * Resolved against the issuer metadata at [issuerUrl][SignProofRequest.issuerUrl].
     */
    val credentialConfigurationId: String,
    /** Supply a fresh issuer challenge from [RequestNonceResult] when the issuer advertises a nonce endpoint. */
    val nonce: String? = null,
    /** Inline key to sign the proof with; takes precedence over [keyId][SignProofRequest.keyId]. */
    val key: DirectSerializedKey? = null,
    /** Wallet signing key ID. Omit to use the request or wallet default. */
    val keyId: String? = null,
    /** Optional holder DID. A DID proof requires a verification method matching the selected key. */
    val did: String? = null,
    /**
     * OAuth `client_id` written as the proof `iss` claim for client-bound token requests.
     * Leave unset for anonymous pre-authorized access (OpenID4VCI 1.0 Appendix F.1).
     */
    val clientId: String? = null,
) {
    init {
        require(credentialConfigurationId.isNotBlank()) {
            "credentialConfigurationId must not be blank"
        }
        require(clientId == null || clientId.isNotBlank()) { "clientId cannot be blank" }
    }
}

/**
 * One signed proof ready for the corresponding Credential Request.
 *
 * @constructor Keep the compact proof private and use it only with its intended issuer.
 */
@Serializable
data class SignProofResult(
    /** Private compact JWT signed by the selected holder key. */
    val proofJwt: String
)

/**
 * Input for signing one proof for each accepted holder.
 *
 * @constructor Select at least one holder binding and the configuration shared by those proofs.
 */
@Serializable
data class SignProofsRequest(
    /** One entry per proof. Use distinct public keys for copies of a credential. */
    val holderBindings: List<CredentialHolderBinding> = listOf(CredentialHolderBinding()),
    /** Credential issuer identifier used for discovery and the proof audience. */
    val issuerUrl: Url,
    /**
     * Credential configuration id whose `proof_types_supported` constrains the proof algorithm.
     * Resolved against the issuer metadata at [issuerUrl][SignProofsRequest.issuerUrl].
     */
    val credentialConfigurationId: String,
    /** Supply a fresh issuer challenge from [RequestNonceResult] when the issuer advertises a nonce endpoint. */
    val nonce: String? = null,
    /** Inline key to sign the proof with; takes precedence over [keyId][SignProofsRequest.keyId]. */
    val key: DirectSerializedKey? = null,
    /** Wallet signing key ID. Omit to use the request or wallet default. */
    val keyId: String? = null,
    /** Optional holder DID. A DID proof requires a verification method matching the selected key. */
    val did: String? = null,
    /**
     * OAuth `client_id` written as the proof `iss` claim for client-bound token requests.
     * Leave unset for anonymous pre-authorized access (OpenID4VCI 1.0 Appendix F.1).
     */
    val clientId: String? = null,
) {
    init {
        require(credentialConfigurationId.isNotBlank()) {
            "credentialConfigurationId must not be blank"
        }
        require(clientId == null || clientId.isNotBlank()) { "clientId cannot be blank" }
    }
}

/**
 * One or more signed JWT proofs. The serializer also supports the single-proof response format.
 *
 * @constructor Wrap all generated proofs, including the single-proof case.
 */
@Serializable(with = SignProofsResult.Companion::class)
data class SignProofsResult(
    /** Complete collection to submit together to the Credential Endpoint. */
    val proofs: Proofs,
) {
    init {
        val jwt = proofs.jwt
        require(!jwt.isNullOrEmpty() && jwt.all { it.isNotBlank() } &&
                proofs.diVp == null && proofs.attestation == null) { "Expected a non-empty collection of JWT proofs" }
    }

    /** Keeps the released single-proof wire shape without adding a second internal proof representation. */
    companion object : KSerializer<SignProofsResult> {
        /** Wire descriptor supporting either one compact proof or a proof collection. */
        override val descriptor: SerialDescriptor = SignProofsWire.serializer().descriptor

        /** Writes the single-proof form for one JWT and the collection form for multiple JWTs. */
        override fun serialize(encoder: Encoder, value: SignProofsResult) {
            val single = value.proofs.jwt?.singleOrNull()
            val wire = if (single != null) SignProofsWire(proofJwt = single) else SignProofsWire(proofs = value.proofs)
            encoder.encodeSerializableValue(SignProofsWire.serializer(), wire)
        }

        /** Accepts exactly one wire form and validates a nonempty collection of JWT proofs. */
        override fun deserialize(decoder: Decoder): SignProofsResult {
            val wire = decoder.decodeSerializableValue(SignProofsWire.serializer())
            require((wire.proofJwt == null) != (wire.proofs == null)) { "Expected proofJwt or proofs, not both" }
            return SignProofsResult(wire.proofs ?: Proofs(jwt = listOf(requireNotNull(wire.proofJwt))))
        }
    }
}

@Serializable
@SerialName("SignProofsResult")
private data class SignProofsWire(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val proofJwt: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val proofs: Proofs? = null,
)
