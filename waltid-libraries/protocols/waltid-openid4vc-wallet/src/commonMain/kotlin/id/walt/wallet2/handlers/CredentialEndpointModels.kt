@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.handlers

import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.errors.CredentialErrorCodes
import id.walt.openid4vci.proofs.Proofs
import io.ktor.http.Url
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Isolated [Credential Request](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html#section-8.2). The caller already holds a token and any required proofs.
 *
 * @constructor Identify the target and supply either a single proof or the complete collection. Storage is opt-in.
 */
@Serializable
data class FetchCredentialRequest(
    /** Credential Endpoint from the reviewed issuer metadata. */
    val credentialEndpoint: Url,
    /** Private authorization token. Use it only at the corresponding issuer endpoints. */
    val accessToken: String,
    /** Issuer metadata key identifying the credential configuration. */
    val credentialConfigurationId: String,
    /** Existing single-proof REST input. Mutually exclusive with [proofs][FetchCredentialRequest.proofs]. */
    val proofJwt: String? = null,
    /** Wallet client identifier for the isolated request. The access token supplies authorization. */
    val clientId: String = Wallet2DefaultClientId,
    /**
     * When true, [WalletIssuanceHandler.fetchCredential] stores the fetched
     * credential(s) when called with a wallet. Defaults to false (stateless).
     *
     * When storing, pass [credentialIssuerBaseUrl][FetchCredentialRequest.credentialIssuerBaseUrl] and optionally [metadata][FetchCredentialRequest.metadata] and [label][FetchCredentialRequest.label]
     * so issuer display metadata and credential labels are persisted the same way as
     * the full pre-authorized receive path. [holderBindings][FetchCredentialRequest.holderBindings] must identify the stored wallet keys
     * selected for storage. Expected public keys come separately from [proofs][FetchCredentialRequest.proofs], including all keys
     * in a nested key attestation. Each returned proof-bound credential must match its evidence and
     * a selected wallet key; fewer or reordered credentials are accepted. Inline holder keys are
     * rejected, and copies require distinct public keys. Attestation authentication belongs to the issuer.
     */
    val storeInWallet: Boolean = false,
    /**
     * Credential issuer base URL used to resolve issuer metadata when [storeInWallet][FetchCredentialRequest.storeInWallet] is true.
     * Typically the same value returned by offer resolution / authorization-url generation.
     */
    val credentialIssuerBaseUrl: String? = null,
    /** Optional sidecar metadata merged with resolved issuer display when storing. */
    val metadata: JsonObject? = null,
    /** Optional credential label override; otherwise derived from credential configuration display. */
    val label: String? = null,
    /**
     * Wallet key used for the proof that the issuer binds into an mdoc MSO DeviceKey. Required when
     * [storeInWallet][FetchCredentialRequest.storeInWallet] stores an mdoc; it must identify the exact key used to create [proofs][FetchCredentialRequest.proofs].
     */
    val keyId: String? = null,
    /** Complete proof collection. Mutually exclusive with the single compact JWT. */
    val proofs: Proofs? = null,
    /** Granted dataset ID to send instead of the configuration ID when the token names a dataset. */
    val credentialIdentifier: String? = null,
    /** Holder keys for this target. Keep the exact selection for collection and local storage. */
    val holderBindings: List<CredentialHolderBinding> = listOf(CredentialHolderBinding()),
    /** Token type returned by the authorization server. */
    val tokenType: String = "Bearer",
    /** Key that sender-constrains the access token, independent of credential holder bindings. */
    val dpopKeyId: String? = null,
) {
    /** Retains the released constructor contract. */
    constructor(
        credentialEndpoint: Url,
        accessToken: String,
        credentialConfigurationId: String,
        proofJwt: String? = null,
        clientId: String = Wallet2DefaultClientId,
        storeInWallet: Boolean = false,
        credentialIssuerBaseUrl: String? = null,
        metadata: JsonObject? = null,
        label: String? = null,
        keyId: String? = null,
    ) : this(
        credentialEndpoint, accessToken, credentialConfigurationId, proofJwt, clientId, storeInWallet,
        credentialIssuerBaseUrl, metadata, label, keyId, proofs = null, credentialIdentifier = null,
        holderBindings = listOf(CredentialHolderBinding()), tokenType = "Bearer", dpopKeyId = null,
    )

    /** Retains the released copy contract and preserves the added fields. */
    fun copy(
        credentialEndpoint: Url = this.credentialEndpoint,
        accessToken: String = this.accessToken,
        credentialConfigurationId: String = this.credentialConfigurationId,
        proofJwt: String? = this.proofJwt,
        clientId: String = this.clientId,
        storeInWallet: Boolean = this.storeInWallet,
        credentialIssuerBaseUrl: String? = this.credentialIssuerBaseUrl,
        metadata: JsonObject? = this.metadata,
        label: String? = this.label,
        keyId: String? = this.keyId,
    ): FetchCredentialRequest = FetchCredentialRequest(
        credentialEndpoint, accessToken, credentialConfigurationId, proofJwt, clientId, storeInWallet,
        credentialIssuerBaseUrl, metadata, label, keyId, proofs = this.proofs,
        credentialIdentifier = this.credentialIdentifier, holderBindings = this.holderBindings,
        tokenType = this.tokenType, dpopKeyId = this.dpopKeyId,
    )

    init {
        require(proofs == null || proofJwt == null) { "Provide proofs or proofJwt, not both" }
        require(proofJwt == null || proofJwt.isNotBlank()) { "proofJwt cannot be blank" }
        require(!storeInWallet || (holderBindings.isNotEmpty() && holderBindings.none { it.key != null })) {
            "Wallet storage requires non-empty wallet-owned holder bindings"
        }
        require(proofs == null || (proofs.diVp == null && proofs.attestation == null &&
            proofs.jwt?.let { it.isNotEmpty() && it.none(String::isBlank) } == true)) { "Supply a non-empty collection of JWT proofs" }
    }

    /** Proof collection sent to the issuer, adapting a single compact proof when needed. */
    val effectiveProofs: Proofs? get() = proofs ?: proofJwt?.let { Proofs(jwt = listOf(it)) }
}

/**
 * Released isolated-fetch result. Detailed progress is available from [FetchCredentialsResult].
 *
 * @constructor Keep returned credential bodies and the optional issuer notification reference private.
 */
@Serializable
data class FetchCredentialResult(
    /** Returned credential bodies. Protect their contents and check storage separately. */
    val rawCredentials: List<String>,
    /** Issuer reference for an optional authenticated notification. Protect it with the grant. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val notificationId: String? = null,
) {
    /** Adapts an immediate result. Throws [CredentialFetchException] for deferred work or an incomplete local save. */
    constructor(result: FetchCredentialsResult) : this(result.releasedRawCredentials(), result.notificationId)
}

/**
 * Complete isolated-fetch progress, including remote deferral and local-save recovery.
 *
 * @constructor Supply either credential bodies with any storage progress or one deferred transaction.
 */
@Serializable
data class FetchCredentialsResult(
    /** Returned credential bodies. Protect their contents and check storage separately. */
    val rawCredentials: List<String> = emptyList(),
    /** Issuer-side collection details when issuance is deferred. Respect the interval before polling. */
    val deferredCredential: DeferredCredentialTransaction? = null,
    /** Local save result, including committed IDs and retained handles when storage is incomplete. */
    val storageOutcome: WalletIssuanceOutcome? = null,
    /** Issuer reference for an optional authenticated notification. Protect it with the grant. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val notificationId: String? = null,
) {
    init {
        require(rawCredentials.isNotEmpty() xor (deferredCredential != null)) {
            "A fetch result must contain credentials or a deferred transaction"
        }
        require(deferredCredential == null || storageOutcome == null) {
            "A deferred response cannot have local storage progress"
        }
        require(storageOutcome == null || storageOutcome is WalletIssuanceOutcome.Stored ||
                storageOutcome is WalletIssuanceOutcome.Failed) {
            "Local storage must either complete or retain its failure"
        }
    }
}

/**
 * The released fetch result cannot represent this progress; do not repeat the issuer request.
 *
 * @constructor Preserve the full result so the caller can resume the correct operation.
 */
class CredentialFetchException(
    /** Actual progress. Resume deferred collection or local storage without fetching again. */
    val result: FetchCredentialsResult,
) : Exception(
    "Credential fetch requires continuation; inspect result instead of fetching again"
)

private fun FetchCredentialsResult.releasedRawCredentials(): List<String> {
    if (deferredCredential != null || storageOutcome is WalletIssuanceOutcome.Failed) {
        throw CredentialFetchException(this)
    }
    return rawCredentials
}

/**
 * Isolated rejection of a credential that was fetched with [FetchCredentialRequest.storeInWallet] left false.
 *
 * Pass [notificationId] and [accessToken] from [FetchCredentialResult] / the token response. Supply
 * either [notificationEndpoint] or [credentialIssuerBaseUrl] so the wallet can resolve the issuer's
 * OpenID4VCI notification endpoint. The isolated rejection request accepts a Bearer token.
 *
 * @constructor Provide the original notification ID, bearer token and either the endpoint or issuer for discovery.
 */
@Serializable
data class RejectIssuedCredentialRequest(
    /** Issuer reference for an optional authenticated notification. Protect it with the grant. */
    val notificationId: String,
    /** Private authorization token. Use it only at the corresponding issuer endpoints. */
    val accessToken: String,
    /** Issuer identifier for discovering the notification endpoint if needed. */
    val credentialIssuerBaseUrl: String? = null,
    /** Trusted endpoint to receive the token and rejection event. */
    val notificationEndpoint: String? = null,
    /** Optional message sent to the issuer. Omit personal information and protocol secrets. */
    val eventDescription: String? = null,
) {
    init {
        require(notificationId.isNotBlank()) { "notificationId must not be blank" }
        require(accessToken.isNotBlank()) { "accessToken cannot be blank" }
        require(!notificationEndpoint.isNullOrBlank() || !credentialIssuerBaseUrl.isNullOrBlank()) {
            "Either notificationEndpoint or credentialIssuerBaseUrl must be provided"
        }
    }

    /** Omits the token. Other fields can still identify the transaction. */
    override fun toString(): String =
        "RejectIssuedCredentialRequest(notificationId=$notificationId, accessToken=<redacted>, " +
            "credentialIssuerBaseUrl=$credentialIssuerBaseUrl, notificationEndpoint=$notificationEndpoint, " +
            "eventDescription=$eventDescription)"
}

/**
 * A sanitized failure returned by an OpenID4VCI Credential Endpoint.
 *
 * The response body is parsed into [credentialError] when it follows the OID4VCI error shape;
 * raw response content, access tokens, and proof material are deliberately not retained.
 *
 * @constructor Preserve HTTP status and any parsed protocol error without retaining a raw response body.
 */
class CredentialEndpointException(
    /** HTTP response status returned by the issuer. */
    val statusCode: Int,
    /** Parsed protocol error when available. Treat descriptions as issuer input. */
    val credentialError: CredentialError? = null,
) : Exception(
    buildString {
        append("Credential endpoint returned HTTP ").append(statusCode)
        credentialError?.error?.let { append(" (").append(it).append(')') }
    }
) {
    /** True for an HTTP 400 invalid_nonce rejection that can require a fresh nonce and newly signed proofs. */
    val isInvalidNonce: Boolean
        get() = statusCode == 400 && credentialError?.error == CredentialErrorCodes.INVALID_NONCE
}

/**
 * One isolated [collection attempt](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html#section-9) using the issuer's transaction ID and the original grant. Mobile callers normally resume the wallet-local delivery instead.
 *
 * @constructor Supply the retained token, target and original holder evidence after waiting the issuer interval.
 */
@Serializable
data class PollDeferredRequest(
    /** The deferred credential endpoint URL from the issuer's metadata. */
    val deferredCredentialEndpoint: Url,
    /** The transaction_id received when the credential was deferred. */
    val transactionId: String,
    /** Access token from the original token response. */
    val accessToken: String,
    /**
     * Credential issuer base URL used to resolve issuer metadata when storing the deferred credential.
     * Pass the same issuer URL used for the original offer so `issuerDisplay` and labels are persisted.
     */
    val credentialIssuerBaseUrl: String? = null,
    /** Credential configuration id used to derive the stored credential label from issuer metadata. */
    val credentialConfigurationId: String? = null,
    /** Optional sidecar metadata merged with resolved issuer display when storing. */
    val metadata: JsonObject? = null,
    /** Optional credential label override; otherwise derived from credential configuration display. */
    val label: String? = null,
    /**
     * Wallet key used for the original proof of possession. Required when the deferred response
     * stores an mdoc; it must identify the exact key used for the original credential request.
     */
    val keyId: String? = null,
    /** Copy from the deferred result to retain single-instance proof-binding validation. */
    val proofRequired: Boolean = false,
    /** Holder keys for this target. Keep the exact selection for collection and local storage. */
    val holderBindings: List<CredentialHolderBinding> = listOf(CredentialHolderBinding()),
    /** Token type returned by the authorization server. */
    val tokenType: String = "Bearer",
    /** Key that sender-constrains the access token, independent of credential holder bindings. */
    val dpopKeyId: String? = null,
    /** Dataset identifier from the original deferred result, when provided by the issuer. */
    val credentialIdentifier: String? = null,
) {
    init {
        require(holderBindings.isNotEmpty() && holderBindings.none { it.key != null }) {
            "Wallet storage requires non-empty wallet-owned holder bindings"
        }
    }

    /** Retains the released constructor contract. */
    constructor(
        deferredCredentialEndpoint: Url,
        transactionId: String,
        accessToken: String,
        credentialIssuerBaseUrl: String? = null,
        credentialConfigurationId: String? = null,
        metadata: JsonObject? = null,
        label: String? = null,
        keyId: String? = null,
    ) : this(
        deferredCredentialEndpoint, transactionId, accessToken, credentialIssuerBaseUrl, credentialConfigurationId,
        metadata, label, keyId, proofRequired = false, holderBindings = listOf(CredentialHolderBinding()),
        tokenType = "Bearer", dpopKeyId = null, credentialIdentifier = null,
    )

    /** Retains the released copy contract and preserves the added fields. */
    fun copy(
        deferredCredentialEndpoint: Url = this.deferredCredentialEndpoint,
        transactionId: String = this.transactionId,
        accessToken: String = this.accessToken,
        credentialIssuerBaseUrl: String? = this.credentialIssuerBaseUrl,
        credentialConfigurationId: String? = this.credentialConfigurationId,
        metadata: JsonObject? = this.metadata,
        label: String? = this.label,
        keyId: String? = this.keyId,
    ): PollDeferredRequest = PollDeferredRequest(
        deferredCredentialEndpoint, transactionId, accessToken, credentialIssuerBaseUrl, credentialConfigurationId,
        metadata, label, keyId, proofRequired = this.proofRequired, holderBindings = this.holderBindings,
        tokenType = this.tokenType, dpopKeyId = this.dpopKeyId, credentialIdentifier = this.credentialIdentifier,
    )
}

/**
 * A successful deferred poll that requires waiting before another attempt.
 *
 * @constructor Keep the issuer transaction reference with its positive minimum wait.
 */
@Serializable
data class DeferredCredentialPending(
    /** Issuer transaction reference for collection. Keep it private and separate from wallet delivery IDs. */
    val transactionId: String,
    /** Minimum delay in seconds before the next collection attempt. */
    val intervalSeconds: Long,
) {
    init {
        require(transactionId.isNotBlank())
        require(intervalSeconds > 0)
    }
}

/**
 * Result of a single isolated poll. Check pending work and local storage failure before reporting completion.
 *
 * @constructor Preserve either the new wait or confirmed IDs and any remaining local-save work.
 */
@Serializable
data class PollDeferredResult(
    /** Wallet-local IDs of confirmed saves, including partial progress. */
    val credentialIds: List<String>,
    /** Issuer wait and transaction reference when another poll is required. */
    val pending: DeferredCredentialPending? = null,
    /** Retained local-save progress after a storage failure; resumption must not poll the issuer again. */
    val storageOutcome: WalletIssuanceOutcome.Failed? = null,
) {
    init {
        require(pending == null || (credentialIds.isEmpty() && storageOutcome == null))
        require(storageOutcome == null || storageOutcome.storedCredentialIds == credentialIds)
    }
}

/**
 * A streaming poll stopped after receipt; the outcome retains committed IDs and local-save handles.
 *
 * @constructor Preserve the failed write and any local continuation.
 */
class CredentialStorageException(
    /** Partial write result. Check confirmed IDs and resume saved work locally. */
    val outcome: WalletIssuanceOutcome.Failed,
) : Exception(outcome.error.message)
