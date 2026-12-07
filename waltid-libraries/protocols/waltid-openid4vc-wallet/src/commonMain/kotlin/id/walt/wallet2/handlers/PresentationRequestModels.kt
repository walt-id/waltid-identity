package id.walt.wallet2.handlers

import id.walt.crypto.keys.DirectSerializedKey
import id.walt.dcql.models.DcqlQuery
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.wallet2.data.StoredCredential
import io.ktor.http.Url
import kotlinx.serialization.Serializable

/**
 * Common contract for request types that carry an untrusted OpenID4VP request URL.
 * Resolution and Request Object authentication always happen inside the wallet.
 */
interface VpRequestSource {
    /** Original untrusted OpenID4VP URL. Resolution can fetch a Request Object. */
    val requestUrl: Url
}

/**
 * Input for the full presentation flow.
 *
 * The wallet resolves the request and applies the configured trust rules before selecting credentials. Plain requests can be unsigned.
 *
 * @constructor Supply the request and any identity overrides only when automatic use of matching credentials is appropriate.
 */
@Serializable
data class PresentCredentialRequest(
    /**
     * The OpenID4VP authorization request as a URL.
     * May be an openid4vp:// URL with inline parameters, or an https:// URL
     * whose request_uri parameter points to the actual request object.
     */
    override val requestUrl: Url,

    /** Inline signing key; takes precedence over [keyId][PresentCredentialRequest.keyId]. */
    val key: DirectSerializedKey? = null,
    /** Wallet signing key ID. Omit for the wallet default. An inline key takes precedence. */
    val keyId: String? = null,
    /** Holder DID hint. Defaults to the wallet DID. Credential binding can require a particular signing key. */
    val did: String? = null,
    /** True enforces the supplied holder policies. False or null evaluates any supplied policies without enforcing their result. Supply policies separately. */
    val runPolicies: Boolean? = null
) : VpRequestSource

/**
 * Automatic presentation from caller-supplied records.
 *
 * @constructor Supply the request and the exact candidate records. The caller owns consent.
 */
@Serializable
data class PresentCredentialIsolatedRequest(
    /** Original untrusted OpenID4VP URL. Resolution can fetch a Request Object. */
    override val requestUrl: Url,
    /** Inline candidate records, including their proof and holder binding. */
    val credentials: List<StoredCredential>,
    /** Inline signing key; takes precedence over [keyId][PresentCredentialIsolatedRequest.keyId]. */
    val key: DirectSerializedKey? = null,
    /** Wallet signing key ID. Omit for the wallet default. An inline key takes precedence. */
    val keyId: String? = null,
    /** Holder DID hint. Defaults to the wallet DID. Credential binding can require a particular signing key. */
    val did: String? = null
) : VpRequestSource

/**
 * Input to the isolated request resolver. No consent session is retained.
 *
 * @constructor Supply the original URL each time you resolve the request.
 */
@Serializable
data class ResolveVpRequestRequest(
    /** Original untrusted OpenID4VP URL. Resolution can fetch a Request Object. */
    override val requestUrl: Url,
) : VpRequestSource

/**
 * Resolved request details for isolated server use. A later fetch can return different terms.
 *
 * @constructor Keep the parameters and query from the same resolution.
 */
@Serializable
data class ResolveVpRequestResult(
    /** Resolved parameters for inspection. A plain request can be unsigned. */
    val authorizationRequest: AuthorizationRequest,
    /** Verifier challenge when present. */
    val nonce: String?,
    /** Claimed verifier identifier. Check authentication separately. */
    val clientId: String?,
    /** Explicit direct-post URI if present. A redirect can use a different field. */
    val responseUri: Url?,
    /** Whether the original URL supplied a Request Object reference. */
    val hasRequestUri: Boolean,
    /** The DCQL query from the authorization request, ready to pass to match-credentials or present. */
    val dcqlQuery: DcqlQuery?,
)

/**
 * DCQL matching against inline records without signing or sending.
 *
 * @constructor Supply the complete query and the candidate records to inspect.
 */
@Serializable
data class MatchCredentialsRequest(
    /** Requested formats, claim constraints and credential sets. */
    val dcqlQuery: DcqlQuery,
    /** Inline candidates in matching order. */
    val credentials: List<StoredCredential>
)

/**
 * Request for matching a DCQL query against the wallet's own credential stores.
 * No credentials need to be supplied inline — they are loaded from the wallet.
 *
 * @constructor Supply the complete query for the wallet to match against its stores.
 */
@Serializable
data class MatchCredentialsFromStoreRequest(
    /** Requested formats, claim constraints and credential sets. */
    val dcqlQuery: DcqlQuery
)

/**
 * Per-query matches. Check the credential sets before assuming the full request can be satisfied.
 *
 * @constructor Count each returned query and credential pair once.
 */
@Serializable
data class MatchCredentialsResult(
    /** DCQL query IDs for which at least one credential matched. */
    val matchedQueryIds: List<String>,
    /** Total number of credential matches across all query IDs. */
    val matchCount: Int,
    /** For each matched query ID, the wallet-assigned IDs of matching credentials. */
    val matchedCredentialIds: Map<String, List<String>>
)
