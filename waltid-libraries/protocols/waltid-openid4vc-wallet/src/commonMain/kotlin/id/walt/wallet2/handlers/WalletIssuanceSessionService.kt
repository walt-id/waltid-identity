package id.walt.wallet2.handlers

import id.walt.errors.ClientStateConflictException
import id.walt.errors.ClientRequestException
import id.walt.wallet2.issuance.CredentialReceiptTrustException
import id.walt.wallet2.issuance.receiptOrigin

import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.selectJwsAlgorithm
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationFailure
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.openid4vci.GrantType
import id.walt.openid4vci.clientauth.ClientAuthenticationMethods
import id.walt.openid4vci.clientauth.attestation.ClientAttestationSigningAlgorithms
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata
import id.walt.wallet2.walletprovider.WalletProviderAuthenticationException
import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import id.walt.openid4vci.offers.CredentialOffer
import id.walt.openid4vci.proofs.ProofType
import id.walt.openid4vci.requests.notification.NotificationEvent
import id.walt.openid4vci.responses.credential.CredentialResponse
import id.walt.wallet2.data.*
import id.walt.wallet2.trust.IssuerNotTrustedException
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import id.waltid.openid4vci.wallet.attestation.ClientAttestationAssembler
import id.waltid.openid4vci.wallet.attestation.ClientAttestationHeaders
import id.waltid.openid4vci.wallet.attestation.ClientAttestationChallengeContext
import id.waltid.openid4vci.wallet.attestation.WalletAttestationChallengeRequestError
import id.waltid.openid4vci.wallet.attestation.WalletAttestationChallengeRequestException
import id.waltid.openid4vci.wallet.authorization.AuthorizationRequestBuilder
import id.waltid.openid4vci.wallet.authorization.PushedAuthorizationRequestExecutor
import id.waltid.openid4vci.wallet.authorization.AuthorizationResponseParser
import id.waltid.openid4vci.wallet.dpop.DPOP_HEADER
import id.waltid.openid4vci.wallet.dpop.DPOP_NONCE_ATTEMPTS
import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE
import id.waltid.openid4vci.wallet.dpop.DPOP_NONCE_HEADER
import id.waltid.openid4vci.wallet.dpop.USE_DPOP_NONCE
import id.waltid.openid4vci.wallet.metadata.ResolvedAuthorizationServerMetadata
import id.waltid.openid4vci.wallet.metadata.IssuerMetadataResolver
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import id.waltid.openid4vci.wallet.metadata.LocalizedMetadata
import id.waltid.openid4vci.wallet.metadata.MetadataSignerTrustType
import id.waltid.openid4vci.wallet.metadata.OfferedCredentialResolver
import id.waltid.openid4vci.wallet.metadata.ResolvedCredentialIssuerMetadata
import id.waltid.openid4vci.wallet.nonce.NonceRequestError
import id.waltid.openid4vci.wallet.nonce.NonceRequestException
import id.waltid.openid4vci.wallet.oauth.ClientConfiguration
import id.waltid.openid4vci.wallet.oauth.PKCEManager
import id.waltid.openid4vci.wallet.offer.CredentialOfferParser
import id.waltid.openid4vci.wallet.offer.CredentialOfferResolver
import id.waltid.openid4vci.wallet.token.DPoPProofFactory
import id.waltid.openid4vci.wallet.token.TokenRequestBuilder
import id.waltid.openid4vci.wallet.token.TokenRequestException
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import id.waltid.openid4vci.wallet.credential.CredentialEncryption
import id.waltid.openid4vci.wallet.credential.acceptCredentialResponse
import id.waltid.openid4vci.wallet.credential.isApplicationJwt
import id.waltid.openid4vci.wallet.credential.CredentialRequestBuilder
import id.waltid.openid4vci.wallet.credential.validateCredentialResponse
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

private typealias PrepareCredentials = suspend (WalletIssuanceBatchSession, List<WalletCredentialSelection>?) -> List<WalletCredentialSelection>?

private val log = KotlinLogging.logger {}
private val crypto2Runtime = CryptoRuntime(defaultSoftwareKeyProviders())

/** Grant selected for a resolved issuance session. */
@Serializable
enum class WalletIssuanceGrant {
    PRE_AUTHORIZED_CODE,
    AUTHORIZATION_CODE,
}

/** Typed transaction-code requirement from a pre-authorized offer. */
@Serializable
data class WalletIssuanceTransactionCode(
    val inputMode: String?,
    val length: Int?,
    val descriptionText: String?,
)

/** Issuer display information safe for an app review screen. */
@Serializable
data class WalletIssuanceIssuerPreview(
    val identifier: String,
    val name: String?,
    val locale: String?,
    val logoUri: String?,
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

    /** Metadata was received in a JWS verified by the configured trust resolver. */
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

/** Offered credential information safe for an app review screen. */
@Serializable
data class WalletIssuanceCredentialPreview(
    val configurationId: String,
    val format: String,
    val name: String?,
    val descriptionText: String?,
    val logoUri: String?,
    val logoAltText: String? = null,
    val backgroundColor: String? = null,
    val backgroundImageUri: String? = null,
    val textColor: String? = null,
    val vct: String? = null,
    val doctype: String? = null,
)

/** Typed offer preview retained by the issuance session. */
@Serializable
data class WalletIssuanceOfferPreview(
    val grant: WalletIssuanceGrant,
    val issuer: WalletIssuanceIssuerPreview,
    val credentials: List<WalletIssuanceCredentialPreview>,
    val transactionCode: WalletIssuanceTransactionCode?,
)

/** Non-secret PKCE metadata bound to an authorization-code session. */
@Serializable
data class WalletIssuancePkceState(
    val codeChallenge: String,
    val codeChallengeMethod: String,
)

/** Browser request and callback binding for an authorization-code session. */
@Serializable
data class WalletIssuanceAuthorization(
    val url: String,
    val state: String,
    val redirectUri: String,
    val pkce: WalletIssuancePkceState,
    val pushedAuthorizationRequestUsed: Boolean,
    val requestUriExpiresAtEpochMilliseconds: Long? = null,
)

/** Public handle returned by [WalletIssuanceSessionService.start]. */
@Serializable
data class WalletIssuanceSession(
    val id: String,
    val offer: WalletIssuanceOfferPreview,
)

/** Batch-aware review of a session, sharing the released offer preview. */
@Serializable
data class WalletIssuanceBatchSession(
    val id: String,
    val offer: WalletIssuanceOfferPreview,
    val batchSize: Int? = null,
    /** Ordered/localized display metadata by configuration ID, using the stored credential sidecar shape. */
    val credentialDisplayMetadata: Map<String, String> = emptyMap(),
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

/** Input used to start either supported grant from one offer. */
@Serializable
data class WalletIssuanceSessionRequest(
    override val offerUrl: Url? = null,
    override val offerJson: JsonObject? = null,
    val key: DirectSerializedKey? = null,
    val keyId: String? = null,
    val did: String? = null,
    val clientId: String = "eudiw-abca",
    val redirectUri: Url = Url("openid://"),
    /**
     * Manual token authentication; see [ReceiveCredentialRequest.tokenRequestHeaders]. Validated
     * before session creation. PAR authenticates independently; issuer refusals retain the session
     * outcome contract. A static manual PoP cannot be regenerated for automatic recovery.
     */
    val tokenRequestHeaders: Map<String, String> = emptyMap(),
    val credentialIssuer: String? = null,
    val credentialConfigurationIds: List<String>? = null,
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
    )

    init {
        if (credentialIssuer == null) checkOfferSource() else {
            require(offerUrl == null && offerJson == null)
            require(credentialIssuer.isNotBlank() && !credentialConfigurationIds.isNullOrEmpty())
        }
        require(clientId.isNotBlank()) { "clientId cannot be blank" }
    }

}

/** Callback continuation supplied after the browser returns to the wallet. */
@Serializable
data class WalletIssuanceAuthorizationCallback(
    val sessionId: String,
    val callbackUri: String,
)

/** Reference returned by either a deferred outcome or the retained continuation listing. */
sealed interface WalletDeferredIssuanceReference {
    val id: String
}

/** Wallet-local retention policy for uncompleted issuance sessions. */
@Serializable
data class WalletIssuanceSessionPolicy(
    val reviewTtl: Duration = 10.minutes,
    val authorizationCallbackTtl: Duration = 10.minutes,
)

/** Released public reference for a credential with a known requested configuration. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class WalletDeferredCredential(
    override val id: String,
    val credentialConfigurationId: String,
    val intervalSeconds: Long?,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val credentialIdentifier: String? = null,
) : WalletDeferredIssuanceReference {
    constructor(id: String, credentialConfigurationId: String, intervalSeconds: Long?) :
        this(id, credentialConfigurationId, intervalSeconds, credentialIdentifier = null)

    /** Retains the released copy contract without discarding the dataset identifier. */
    fun copy(
        id: String = this.id,
        credentialConfigurationId: String = this.credentialConfigurationId,
        intervalSeconds: Long? = this.intervalSeconds,
    ): WalletDeferredCredential = WalletDeferredCredential(id, credentialConfigurationId, intervalSeconds, credentialIdentifier)

    constructor(continuation: WalletIssuanceContinuation) : this(
        continuation.id,
        continuation.credentialConfigurationId ?: throw WalletIssuanceContinuationException(listOf(continuation)),
        continuation.intervalSeconds,
        continuation.credentialIdentifier,
    )
}

/** Retained issuance work, including local-save recovery whose original configuration may be unknown. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class WalletIssuanceContinuation(
    override val id: String,
    val credentialConfigurationId: String? = null,
    val intervalSeconds: Long? = null,
    val credentialIdentifier: String? = null,
    /** Current retained state when returned by [WalletIssuanceSessionService.listIssuanceContinuations]. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val status: WalletIssuanceContinuationStatus = WalletIssuanceContinuationStatus.UNRESOLVED,
    /** Issuer display metadata only; never credential values or protocol continuation secrets. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val displayMetadataJson: String? = null,
) : WalletDeferredIssuanceReference {
    constructor(deferred: WalletDeferredCredential) : this(
        deferred.id, deferred.credentialConfigurationId, deferred.intervalSeconds, deferred.credentialIdentifier,
    )
}

/** A presentation hint, not permission to bypass the checks performed by resumeDeferred. */
@Serializable
enum class WalletIssuanceContinuationStatus {
    UNRESOLVED,
    AWAITING_ISSUER,
    AWAITING_LOCAL_SAVE,
    REMOTE_OUTCOME_UNCERTAIN,
    STORAGE_OUTCOME_UNCERTAIN,
}

/** The released configured-only listing cannot describe every retained local-save handle. */
class WalletIssuanceContinuationException(val continuations: List<WalletIssuanceContinuation>) : Exception(
    "Retained local-save work has no configuration metadata; use listIssuanceContinuations."
)

/** Stable failure categories returned without protocol secrets or response bodies. */
@Serializable
enum class WalletIssuanceErrorCode {
    INVALID_SESSION,
    INVALID_CALLBACK,
    INVALID_INPUT,
    AUTHORIZATION_FAILED,
    ISSUER_METADATA,
    ISSUER_RESPONSE,
    NETWORK,
    REMOTE_OUTCOME_UNCERTAIN,
    STORAGE_OUTCOME_UNCERTAIN,
    CRYPTO,
    STORAGE,
    PROTOCOL,

    /** The wallet's issuance trust refused the issuer of a received credential. No credentials from this issuer response were stored. */
    ISSUER_NOT_TRUSTED,

    /**
     * The wallet's issuance trust could not judge the issuer: its trust source is not configured, failed or gave no
     * answer. No credentials from this issuer response were stored.
     */
    ISSUER_TRUST_UNAVAILABLE,
    ISSUER_TRUST,
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WalletIssuanceError(
    val code: WalletIssuanceErrorCode,
    val message: String,
    /** Whether the caller may submit the same reviewed offer again after this transition. */
    val canRetryOffer: Boolean = false,
    /** True when [WalletIssuanceErrorCode.ISSUER_RESPONSE] identifies a credential rejected by the host's receipt profile. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val issuerTrustFailed: Boolean = false,
) {
    init {
        require(!issuerTrustFailed || code == WalletIssuanceErrorCode.ISSUER_RESPONSE)
    }

    constructor(code: WalletIssuanceErrorCode, message: String, canRetryOffer: Boolean = false) :
        this(code, message, canRetryOffer, false)

    constructor(code: WalletIssuanceErrorCode, message: String) : this(code, message, false, false)

    /** Preserves the released copy signatures and the detail for an issuer-response failure. */
    fun copy(
        code: WalletIssuanceErrorCode = this.code,
        message: String = this.message,
        canRetryOffer: Boolean = this.canRetryOffer,
    ): WalletIssuanceError = WalletIssuanceError(
        code, message, canRetryOffer, issuerTrustFailed && code == WalletIssuanceErrorCode.ISSUER_RESPONSE,
    )

    fun copy(code: WalletIssuanceErrorCode = this.code, message: String = this.message): WalletIssuanceError =
        copy(code, message, canRetryOffer)
}

/** Terminal or pending result of an issuance-session transition. */
@Serializable
sealed interface WalletIssuanceOutcome {
    val sessionId: String

    @Serializable
    @kotlinx.serialization.SerialName("stored")
    data class Stored(
        override val sessionId: String,
        val credentialIds: List<String>,
    ) : WalletIssuanceOutcome

    @Serializable
    @kotlinx.serialization.SerialName("deferred")
    data class Deferred(
        override val sessionId: String,
        val storedCredentialIds: List<String>,
        val credentials: List<WalletDeferredCredential>,
    ) : WalletIssuanceOutcome

    @Serializable
    @kotlinx.serialization.SerialName("cancelled")
    data class Cancelled(
        override val sessionId: String,
    ) : WalletIssuanceOutcome

    @Serializable
    @kotlinx.serialization.SerialName("failed")
    data class Failed(
        override val sessionId: String,
        val error: WalletIssuanceError,
        val storedCredentialIds: List<String> = emptyList(),
        val deferredCredentials: List<WalletIssuanceContinuation> = emptyList(),
        val failure: CredentialIssuanceFailure? = null,
        /** Whether the holder can explicitly retry signing with this session ID. */
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val signingApprovalRequired: Boolean = false,
    ) : WalletIssuanceOutcome {
        init {
            require(!signingApprovalRequired || !error.canRetryOffer) {
                "An issuance offer cannot be resubmitted while signing approval is required"
            }
        }

        constructor(
            sessionId: String,
            error: WalletIssuanceError,
            storedCredentialIds: List<String> = emptyList(),
            deferredCredentials: List<WalletIssuanceContinuation> = emptyList(),
            failure: CredentialIssuanceFailure? = null,
        ) : this(sessionId, error, storedCredentialIds, deferredCredentials, failure, signingApprovalRequired = false)

        constructor(
            sessionId: String,
            error: WalletIssuanceError,
            storedCredentialIds: List<String> = emptyList(),
        ) : this(sessionId, error, storedCredentialIds, deferredCredentials = emptyList(), failure = null)

        /** Retains the released copy contract and all newly retained progress. */
        fun copy(
            sessionId: String = this.sessionId,
            error: WalletIssuanceError = this.error,
            storedCredentialIds: List<String> = this.storedCredentialIds,
        ): Failed = copy(sessionId, error, storedCredentialIds, deferredCredentials, failure, signingApprovalRequired)

        fun copy(
            sessionId: String = this.sessionId,
            error: WalletIssuanceError = this.error,
            storedCredentialIds: List<String> = this.storedCredentialIds,
            deferredCredentials: List<WalletIssuanceContinuation> = this.deferredCredentials,
            failure: CredentialIssuanceFailure? = this.failure,
        ): Failed = copy(sessionId, error, storedCredentialIds, deferredCredentials, failure, signingApprovalRequired)
    }
}

/**
 * Stateful OpenID4VCI 1.0 engine shared by pre-authorized and authorization-code grants.
 *
 * Protocol secrets stay behind the engine. Public handles contain review data and callback state,
 * while transitions are validated against an authoritative single-use record. A configured
 * [WalletIssuanceSessionStore] makes active and deferred continuations process-durable.
 */
@OptIn(WalletIssuanceIntegrationApi::class)
class WalletIssuanceSessionService(
    private val wallet: Wallet,
    private val attestationAssembler: ClientAttestationAssembler? = null,
    private val metadataTrustResolver: CredentialIssuerMetadataTrustResolver? = null,
    private val onEvent: suspend (WalletSessionEvent) -> Unit = {},
    sessionStore: WalletIssuanceSessionStore? = null,
    httpClient: HttpClient? = null,
    private val sessionPolicy: WalletIssuanceSessionPolicy = WalletIssuanceSessionPolicy(),
    private val now: () -> Instant = { Clock.System.now() },
    runtimeState: WalletIssuanceSessionState?,
) : AutoCloseable {
    /** Creates an engine with its own runtime state; retains the released constructor contract. */
    constructor(
        wallet: Wallet,
        attestationAssembler: ClientAttestationAssembler? = null,
        metadataTrustResolver: CredentialIssuerMetadataTrustResolver? = null,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        sessionStore: WalletIssuanceSessionStore? = null,
        httpClient: HttpClient? = null,
        sessionPolicy: WalletIssuanceSessionPolicy = WalletIssuanceSessionPolicy(),
        now: () -> Instant = { Clock.System.now() },
    ) : this(wallet, attestationAssembler, metadataTrustResolver, onEvent, sessionStore, httpClient, sessionPolicy, now, null)

    private val runtime = (runtimeState ?: WalletIssuanceSessionState(wallet.id, sessionStore)).also {
        require(sessionStore == null || sessionStore === it.store) { "Conflicting issuance stores" }
    }
    private val sessionStore = runtime.store

    init {
        require(runtime.walletId == wallet.id) { "Issuance state belongs to a different wallet" }
        require(sessionPolicy.reviewTtl > Duration.ZERO) { "reviewTtl must be positive" }
        require(sessionPolicy.authorizationCallbackTtl > Duration.ZERO) {
            "authorizationCallbackTtl must be positive"
        }
    }

    private val ownedFetcher = if (httpClient == null) WebDataFetcher(WebDataFetcherId.WALLET2_ISSUANCE_HANDLER) else null
    private val httpClient = httpClient ?: requireNotNull(ownedFetcher).httpClient

    /** Releases the transport created by this service. Persisted continuations can be reopened by another wallet. */
    override fun close() {
        ownedFetcher?.close()
    }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val optInHolderDids = wallet.holderDidPolicy is HolderDidPolicy.OptIn
    private val mutex = runtime.mutex
    private val sessions = runtime.sessions
    private val deferred = runtime.deferred
    private val pollingDeferred = runtime.pollingDeferred

    /**
     * Resolves and binds an offer using the wallet's current language preferences.
     *
     * The selected review preview, rather than the locale configuration, is retained with the
     * session so restored continuations preserve exactly what the user accepted.
     */
    suspend fun start(
        request: WalletIssuanceSessionRequest,
        preferredLocales: List<String> = emptyList(),
    ): WalletIssuanceSession = startSession(request.offerRequest(), preferredLocales, request.clientId, request.redirectUri.toString()).public

    /** Starts the same retained session and also exposes the issuer's batch capability. */
    suspend fun startBatch(
        request: WalletIssuanceSessionRequest,
        preferredLocales: List<String> = emptyList(),
    ): WalletIssuanceBatchSession = startSession(request.offerRequest(), preferredLocales, request.clientId, request.redirectUri.toString()).toBatchSession()

    /** Resolves the offer without requiring a browser registration or a pre-authorized client identity. */
    suspend fun startBatch(
        request: WalletIssuanceOfferRequest,
        preferredLocales: List<String> = emptyList(),
    ): WalletIssuanceBatchSession = startSession(request, preferredLocales, null, null).toBatchSession()

    /** Returns the retained offer while it still awaits the holder's acceptance. */
    suspend fun reviewBatch(sessionId: String): WalletIssuanceBatchSession? {
        val active = loadActive(sessionId) ?: return null
        return mutex.withLock { active.takeIf { sessions[sessionId] === it && it.state == SessionState.AWAITING_ACCEPTANCE }?.toBatchSession() }
    }

    private fun ActiveSession.toBatchSession(): WalletIssuanceBatchSession = WalletIssuanceBatchSession(
        public.id, public.offer, resolved.issuerMetadata.metadata.batchCredentialIssuance?.batchSize,
        credentialDisplayMetadata = resolved.offeredCredentials.mapNotNull { credential ->
            storedCredentialDisplayMetadata(resolved.issuerMetadata.metadata, credential.credentialConfigurationId)
                ?.let { credential.credentialConfigurationId to it.toString() }
        }.toMap(),
    )

    private suspend fun startSession(
        request: WalletIssuanceOfferRequest,
        preferredLocales: List<String>,
        clientId: String?,
        redirectUri: String?,
    ): ActiveSession {
        parseManualClientAttestationHeaders(request.tokenRequestHeaders)
        ensureOpen()
        val keyMaterial = resolveIssuanceKeyMaterial(request.key, request.keyId)
        val resolved = resolve(request, preferredLocales, keyMaterial)

        val sessionId = Uuid.random().toString()
        val publicSession = WalletIssuanceSession(
            id = sessionId,
            offer = resolved.toPreview(preferredLocales),
        )
        val selectedKeyId = request.keyId ?: if (request.key == null) {
            keyMaterial.keyId.takeIf { it.isNotBlank() }
                ?: wallet.defaultKeyId
                ?: wallet.listAllKeys().firstOrNull()?.keyId
        } else {
            keyMaterial.keyId.takeIf { it.isNotBlank() }
        }
        val active = ActiveSession(
            public = publicSession,
            request = request,
            clientId = clientId,
            redirectUri = redirectUri,
            resolved = resolved,
            keyMaterial = keyMaterial,
            keyId = selectedKeyId,
            authorization = null,
            attestationChallenge = resolved.discoveryHeaders[CLIENT_ATTESTATION_CHALLENGE],
            authorizationServerDpopNonce = resolved.discoveryHeaders[DPOP_NONCE_HEADER],
            state = SessionState.AWAITING_ACCEPTANCE,
            expiresAtEpochMilliseconds = nowEpochMilliseconds() +
                    sessionPolicy.reviewTtl.inWholeMilliseconds,
        )
        try {
            mutex.withLock {
                check(!runtime.closed) { "Wallet issuance is closed" }
                val evicted = if (sessions.size >= MAX_ACTIVE_SESSIONS) {
                    sessions.values.firstOrNull { it.state != SessionState.PROCESSING }
                        ?.let { sessions.remove(it.public.id) }
                } else null
                evicted?.let { removePersistedActive(it) }
                sessions[sessionId] = active
                persistActive(active)
            }
            prunePersistedActiveSessions()
        } catch (error: CancellationException) {
            invalidateActiveSessionBestEffort(sessionId)
            throw error
        } catch (error: Exception) {
            invalidateActiveSessionBestEffort(sessionId)
            throw error
        }
        try {
            emitEvent(WalletSessionEvent.issuance_offer_resolved)
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                mutex.withLock { sessions.remove(sessionId) }
                removePersistedActive(active)
            }
            throw error
        }
        return active
    }

    /** Reads the local review without starting authorization, issuing credentials, or preparing keys. */
    suspend fun reviewState(sessionId: String): WalletIssuanceReviewState {
        val active = try {
            loadActive(sessionId)
        } catch (error: IssuanceStageException) {
            // A persisted processing marker may still belong to another wallet instance.
            if (error.code != WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN) throw error
            null
        }
        return mutex.withLock {
            when {
                active == null || sessions[sessionId] !== active || active.state != SessionState.AWAITING_ACCEPTANCE ->
                    WalletIssuanceReviewState.UNAVAILABLE
                active.hasFixedHolders -> WalletIssuanceReviewState.ACCEPTED
                else -> WalletIssuanceReviewState.EDITABLE
            }
        }
    }

    /**
     * Starts the authorization-code browser request for an accepted session.
     *
     * PAR, state, PKCE and client-attestation material are created only at this boundary.
     */
    suspend fun beginAuthorization(sessionId: String): WalletIssuanceAuthorization =
        beginAuthorization(sessionId, credentials = null)

    /** Starts authorization with the holder selections accepted by the caller. */
    suspend fun beginAuthorization(sessionId: String, credentials: List<WalletCredentialSelection>?): WalletIssuanceAuthorization =
        beginAuthorization(sessionId, credentials?.map { ReviewedCredentialSelection.Existing(it) },
            if (credentials == null) null else { _, _ -> credentials }, onCredentialsAccepted = {})

    /**
     * Prepares keys only after claiming the session. Pass a review when preparation can generate new keys,
     * so opt-in wallets can recognize exact repeats without calling preparation again.
     * Notifies a key-owning adapter after selection validation, before retaining keys or starting authorization.
     * Until [onCredentialsAccepted] is invoked, newly prepared keys have not entered this issuance session.
     * Once invoked, retain them even if persistence or remote work subsequently fails or is cancelled.
     */
    suspend fun beginAuthorization(
        sessionId: String,
        prepareCredentials: PrepareCredentials?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceAuthorization = beginAuthorization(sessionId, null, prepareCredentials, onCredentialsAccepted)

    /** Starts authorization and keeps the original review alongside the resolved holders. */
    @WalletIssuanceIntegrationApi
    suspend fun beginAuthorization(
        sessionId: String,
        reviewedSelections: List<ReviewedCredentialSelection>?,
        prepareCredentials: PrepareCredentials?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceAuthorization = beginAuthorization(sessionId, null, prepareCredentials, onCredentialsAccepted)

    /** Binds the exact registered redirect and client at the accepted browser grant. */
    suspend fun beginAuthorization(
        sessionId: String,
        registration: ClientConfiguration?,
        prepareCredentials: suspend (WalletIssuanceBatchSession, List<WalletCredentialSelection>?) -> List<WalletCredentialSelection>?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceAuthorization {
        val active = beginTransition(sessionId, SessionState.AWAITING_ACCEPTANCE, WalletIssuanceGrant.AUTHORIZATION_CODE)
            ?: throw ClientStateConflictException("Issuance session is not awaiting browser acceptance")

        try {
            val client = registration ?: active.clientConfiguration()
            val redirect = client.primaryRedirectUri
            check(redirect.isNotBlank() && redirect == redirect.trim()) { "Invalid registered redirect URI" }
            check(active.clientId == null || active.clientId == client.clientId) { "Issuance client changed" }
            check(active.redirectUri == null || active.redirectUri == redirect) { "Issuance redirect changed" }
            active.clientId = client.clientId
            active.redirectUri = redirect
            acceptSelections(active, prepareCredentials(active.toBatchSession(), active.selections?.map { it.selection }))
            onCredentialsAccepted()
            persistActive(active)
            val authorization = buildAuthorization(active)
            mutex.withLock {
                if (sessions[sessionId] !== active || active.state != SessionState.PROCESSING) {
                    throw ClientStateConflictException("Issuance session changed while authorization was being built")
                }
                active.authorization = authorization
                active.state = SessionState.AWAITING_CALLBACK
                active.expiresAtEpochMilliseconds = nowEpochMilliseconds() +
                        sessionPolicy.authorizationCallbackTtl.inWholeMilliseconds
                persistActive(active)
            }
            return authorization.public
        } catch (error: CancellationException) {
            invalidateActiveSessionBestEffort(sessionId)
            throw error
        } catch (error: IllegalArgumentException) {
            if (optInHolderDids && error is InvalidIssuanceHolder) {
                rollbackAuthorizationStart(active)
            } else {
                removeSession(sessionId)
            }
            throw error
        } catch (error: Exception) {
            rollbackAuthorizationStart(active)
            throw error
        }
    }

    /** Continues a pre-authorized session with the separately delivered transaction code. */
    suspend fun continuePreAuthorized(sessionId: String, transactionCode: String? = null): WalletIssuanceOutcome =
        continuePreAuthorized(sessionId, transactionCode, credentials = null)

    /** Continues pre-authorized issuance with the holder selections accepted by the caller. */
    suspend fun continuePreAuthorized(sessionId: String, transactionCode: String? = null, credentials: List<WalletCredentialSelection>?): WalletIssuanceOutcome =
        continuePreAuthorized(sessionId, transactionCode, credentials?.map { ReviewedCredentialSelection.Existing(it) },
            if (credentials == null) null else { _, _ -> credentials }, onCredentialsAccepted = {})

    /** Transfers prepared-key ownership at the same acceptance boundary as [beginAuthorization]. */
    suspend fun continuePreAuthorized(
        sessionId: String,
        transactionCode: String?,
        prepareCredentials: PrepareCredentials?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceOutcome = continuePreAuthorized(sessionId, transactionCode, null, prepareCredentials, onCredentialsAccepted)

    /** Accepts a review alongside the prepared holders, so a retry can reuse the same keys. */
    @WalletIssuanceIntegrationApi
    suspend fun continuePreAuthorized(
        sessionId: String,
        transactionCode: String?,
        reviewedSelections: List<ReviewedCredentialSelection>?,
        prepareCredentials: PrepareCredentials?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceOutcome = continuePreAuthorized(sessionId, transactionCode, null, prepareCredentials, onCredentialsAccepted)

    /** Accepts a pre-authorized grant with the registered client when the server requires one. */
    suspend fun continuePreAuthorized(
        sessionId: String,
        transactionCode: String?,
        clientId: String?,
        prepareCredentials: suspend (WalletIssuanceBatchSession, List<WalletCredentialSelection>?) -> List<WalletCredentialSelection>?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceOutcome {
        val active = try {
            beginTransition(sessionId, SessionState.AWAITING_ACCEPTANCE, WalletIssuanceGrant.PRE_AUTHORIZED_CODE)
        } catch (error: CancellationException) {
            throw error
        } catch (_: ActiveSessionReadException) {
            return failed(sessionId, WalletIssuanceErrorCode.STORAGE, retry = IssuanceRetry.OFFER)
        } catch (error: IssuanceStageException) {
            return failed(sessionId, error.code)
        } catch (error: Exception) {
            log.error { "Could not load issuance session for pre-authorized issuance (${error::class.simpleName})" }
            return failed(sessionId, WalletIssuanceErrorCode.STORAGE)
        } ?: return invalidSession(sessionId)
        val grant = active.resolved.offer?.grants?.preAuthorizedCode
            ?: return failAndRemove(active, WalletIssuanceErrorCode.INVALID_SESSION)
        if (clientId != null && (clientId.isBlank() || active.clientId?.let { it != clientId } == true)) {
            return restoreOfferAfterFailure(active, WalletIssuanceErrorCode.INVALID_INPUT)
        }
        val effectiveClientId = clientId ?: active.clientId
        val metadata = active.resolved.authorizationServerMetadata
        val requiresClient = metadata.preAuthorizedGrantAnonymousAccessSupported != true ||
            active.request.tokenRequestHeaders.isNotEmpty() ||
            (attestationAssembler != null && metadata.tokenEndpointAuthMethodsSupported
                ?.contains(ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH) == true)
        if (requiresClient && effectiveClientId == null) {
            return restoreOfferAfterFailure(active, WalletIssuanceErrorCode.INVALID_INPUT)
        }
        active.clientId = effectiveClientId
        val requirement = grant.txCode
        // OpenID4VCI 1.0 §6.3: a tx_code may only be sent when the offer's grant requested one.
        // Issuers now reject an unsolicited tx_code, so never forward one the offer did not ask for.
        val effectiveTransactionCode = transactionCode?.takeIf { requirement != null }
        try {
            recordReview(active, reviewedSelections, prepareCredentials != null)
        } catch (error: InvalidIssuanceHolder) {
            return restoreOfferAfterFailure(active, WalletIssuanceErrorCode.INVALID_INPUT, error.message)
        }
        if (requirement != null && transactionCode.isNullOrBlank()) {
            return restoreOfferAfterFailure(active, WalletIssuanceErrorCode.INVALID_INPUT)
        }
        try {
            acceptSelections(active, prepareCredentials)
            onCredentialsAccepted()
        } catch (error: CancellationException) {
            withContext(NonCancellable) { restoreOffer(active) }
            throw error
        } catch (error: IllegalArgumentException) {
            val message = (error as? InvalidIssuanceHolder)?.message?.takeIf { optInHolderDids }
            return restoreOfferAfterFailure(active, WalletIssuanceErrorCode.INVALID_INPUT, message)
        } catch (_: Exception) {
            return restoreOfferAfterFailure(active, WalletIssuanceErrorCode.CRYPTO)
        }
        try {
            persistActive(active)
        } catch (error: CancellationException) {
            withContext(NonCancellable) { restoreOffer(active) }
            throw error
        } catch (error: Exception) {
            log.error { "Could not persist accepted issuance session (${error::class.simpleName})" }
            return failAndRemove(active, WalletIssuanceErrorCode.STORAGE)
        }
        return complete(active, retryTokenRejection = requirement != null) {
            tokenForPreAuthorized(active, grant.preAuthorizedCode, effectiveTransactionCode)
        }
    }

    /** Strictly validates and consumes an authorization callback before exchanging its code. */
    suspend fun continueAuthorization(callback: WalletIssuanceAuthorizationCallback): WalletIssuanceOutcome {
        val active = try {
            beginTransition(callback.sessionId, SessionState.AWAITING_CALLBACK)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IssuanceStageException) {
            return failed(callback.sessionId, error.code)
        } catch (error: Exception) {
            log.error { "Could not load issuance session for authorization callback (${error::class.simpleName})" }
            return failed(callback.sessionId, WalletIssuanceErrorCode.STORAGE)
        } ?: return invalidSession(callback.sessionId)
        val authorization = active.authorization
            ?: return failAndRemove(active, WalletIssuanceErrorCode.INVALID_SESSION)
        val parsed = try {
            AuthorizationResponseParser.parseAuthorizationResponse(
                redirectUri = callback.callbackUri,
                expectedState = authorization.public.state,
                expectedRedirectUri = authorization.public.redirectUri,
                expectedIssuer = active.resolved.authorizationServerMetadata.issuer,
                requireIssuer = active.resolved.authorizationServerMetadata.authorizationResponseIssParameterSupported == true,
            )
        } catch (error: AuthorizationResponseParser.AuthorizationErrorException) {
            return if (error.authError.error == "access_denied") {
                removeSession(callback.sessionId)
                WalletIssuanceOutcome.Cancelled(callback.sessionId)
            } else {
                failAndRemove(active, WalletIssuanceErrorCode.AUTHORIZATION_FAILED)
            }
        } catch (_: Exception) {
            return failAndRemove(active, WalletIssuanceErrorCode.INVALID_CALLBACK)
        }
        return complete(active) {
            tokenForAuthorizationCode(active, parsed.code, authorization.pkce.codeVerifier)
        }
    }

    /** Approves an already exchanged grant using the accepted targets and their original holder keys. */
    suspend fun retrySigning(sessionId: String): WalletIssuanceOutcome {
        val active = try {
            beginTransition(sessionId, SessionState.AWAITING_SIGNATURE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ActiveSessionReadException) {
            return failed(sessionId, WalletIssuanceErrorCode.STORAGE, retry = IssuanceRetry.SIGNING,
                message = "Could not read the issuance session. Try approving signing again.")
        } catch (error: IssuanceStageException) {
            return failed(sessionId, error.code)
        } catch (_: Exception) {
            return failed(sessionId, WalletIssuanceErrorCode.STORAGE)
        } ?: return invalidSession(sessionId)
        return complete(active)
    }

    /** Declines only signing, even after the approval expired or the original key became unavailable. */
    suspend fun declineSigning(sessionId: String): WalletIssuanceOutcome = try {
        mutex.withLock {
            val cached = sessions[sessionId]
            val record = sessionStore?.get(activeRecordId(sessionId))
            val state = when {
                cached != null && (!cached.persistable || sessionStore == null || cached.persistedSnapshot == record) -> cached.state
                record != null -> json.decodeFromString<PersistedActiveSession>(record.payload).state
                else -> null
            }
            if (state != null && state != SessionState.AWAITING_SIGNATURE) return@withLock invalidSession(sessionId)
            if (record != null && !removeUnchangedRecord(record)) return@withLock invalidSession(sessionId)
            sessions.remove(sessionId)
            WalletIssuanceOutcome.Cancelled(sessionId)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        failed(sessionId, WalletIssuanceErrorCode.STORAGE, message = "Could not save the signing decision. Try declining again.")
    }

    /** Cancels idle work. A transition already processing a remote response must finish first. */
    suspend fun cancel(sessionId: String): WalletIssuanceOutcome {
        val active = try {
            loadActive(sessionId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IssuanceStageException) {
            return failed(sessionId, error.code)
        } catch (error: Exception) {
            log.error { "Could not load issuance session for cancellation (${error::class.simpleName})" }
            return failed(sessionId, WalletIssuanceErrorCode.STORAGE)
        }
        return try {
            mutex.withLock {
                val persisted = sessionStore?.list().orEmpty().filter { it.sessionId == sessionId }
                val deferredIds = deferred.values.filter { it.sessionId == sessionId }.map { it.public.id } +
                    persisted.filter { it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL }
                        .map { decodePersistedDeferred(it).public.id }
                if (active?.state == SessionState.PROCESSING || deferredIds.any { it in pollingDeferred } ||
                    persisted.any { it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION &&
                        json.decodeFromString<PersistedActiveSession>(it.payload).state == SessionState.PROCESSING } ||
                    persisted.any { it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL &&
                        decodePersistedDeferred(it).claimed }) {
                    return@withLock invalidSession(sessionId)
                }
                for (record in persisted) {
                    if (!removeUnchangedRecord(record)) return@withLock invalidSession(sessionId)
                }
                val activeRemoved = sessions.remove(sessionId) != null
                val deferredRemoved = deferred.entries.removeAll { it.value.sessionId == sessionId }
                if (activeRemoved || deferredRemoved || persisted.isNotEmpty()) WalletIssuanceOutcome.Cancelled(sessionId)
                else invalidSession(sessionId)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.error { "Could not cancel issuance session (${error::class.simpleName})" }
            failed(sessionId, WalletIssuanceErrorCode.STORAGE)
        }
    }

    /**
     * Removes idle continuations. Rejects clearing while the shared runtime is issuing or polling so an
     * accepted remote response cannot recreate a continuation after clearing reports success.
     */
    suspend fun clearSessions() = clearSessions(close = false)

    /**
     * Permanently stops this wallet runtime before its stores are deleted. Abandons persisted
     * operations whose outcome is uncertain without replaying them. Locally running work must finish
     * first; conditional removal fences writers still holding an older persisted continuation.
     */
    suspend fun closeSessions() = clearSessions(close = true)

    /**
     * Excludes new local work while the backend destroys the wallet. A failed destruction leaves
     * this runtime and its continuations usable. Transactional backends must delete the parent and
     * continuations together; runtime closure follows that commit, never precedes it.
     */
    suspend fun closeSessions(destroyBackingWallet: suspend () -> Unit) =
        clearSessions(close = true, destroyBackingWallet = destroyBackingWallet)

    internal suspend fun ensureOpen() = mutex.withLock {
        check(!runtime.closed) { "Wallet issuance is closed" }
    }

    private suspend fun clearSessions(close: Boolean, destroyBackingWallet: (suspend () -> Unit)? = null) {
        withContext(NonCancellable) {
            mutex.withLock {
                if (runtime.closed) {
                    destroyBackingWallet?.invoke()
                    return@withLock
                }
                if (pollingDeferred.isNotEmpty() || sessions.values.any { it.state == SessionState.PROCESSING }) {
                    throw ClientStateConflictException("Cannot clear issuance sessions while issuance is in progress")
                }
                destroyBackingWallet?.let { destroy ->
                    destroy()
                    // The parent deletion has committed. Even failed orphan cleanup must not reopen it.
                    runtime.closed = true
                    sessions.clear()
                    deferred.clear()
                }
                sessionStore?.let { store ->
                    val records = store.list()
                    check(close || records.none { it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION &&
                        runCatching { json.decodeFromString<PersistedActiveSession>(it.payload) }
                            .getOrNull()?.state == SessionState.PROCESSING }) {
                        "Cannot clear an issuance session with an unresolved operation"
                    }
                    check(close || records.none { it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL &&
                        // Unreadable records cannot be resumed, but wallet deletion must still remove them.
                        runCatching { decodePersistedDeferred(it) }
                            .getOrNull()?.claimed == true }) {
                        "Cannot clear an issuance continuation with an unresolved operation"
                    }
                    records.forEach { record ->
                        check(removeUnchangedRecord(record)) { "Issuance continuation changed while clearing" }
                    }
                }
                runtime.clearChallenges()
                sessions.clear()
                deferred.clear()
                runtime.closed = close
            }
        }
    }

    /** Retains the released configured-only list contract, with no invented configuration metadata. */
    suspend fun listDeferredCredentials(): List<WalletDeferredCredential> {
        val continuations = listIssuanceContinuations()
        if (continuations.any { it.credentialConfigurationId == null }) throw WalletIssuanceContinuationException(continuations)
        return continuations.map(::WalletDeferredCredential)
    }

    /** Lists retained work after cancellation, partial failure or process recreation without polling. */
    suspend fun listIssuanceContinuations(): List<WalletIssuanceContinuation> {
        val results = linkedMapOf<String, WalletIssuanceContinuation>()
        val persistedRecords = sessionStore?.list().orEmpty().associateBy { it.id }
        persistedRecords.values
            .filter { it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL }
            .forEach { record ->
                val persisted = decodePersistedDeferred(record)
                require(record.id == deferredRecordId(persisted.public.id) && record.sessionId == persisted.sessionId) {
                    "Stored deferred credential binding is invalid"
                }
                results[persisted.public.id] = persisted.public.withPresentation(
                    remote = persisted.content is PersistedDeferredContent.Remote,
                    claimed = persisted.claimed,
                    metadata = when (val content = persisted.content) {
                        is PersistedDeferredContent.Remote -> content.request.metadata?.displayMetadata()
                        is PersistedDeferredContent.Received -> content.credentials.commonDisplayMetadata()
                    },
                )
            }
        // Unsaved progress remains valid only while its durable predecessor is still current.
        mutex.withLock {
            deferred.values.filter { record ->
                sessionStore == null || !record.persistable ||
                    persistedRecords[deferredRecordId(record.public.id)] == record.persistedSnapshot
            }.forEach { record ->
                results[record.public.id] = record.public.withPresentation(
                    remote = record.content is DeferredContent.Remote,
                    claimed = record.claimed,
                    metadata = when (val content = record.content) {
                        is DeferredContent.Remote -> content.request.metadata?.displayMetadata()
                        is DeferredContent.Received -> content.credentials.commonDisplayMetadata()
                    },
                )
            }
        }
        return results.values.toList()
    }

    private fun WalletIssuanceContinuation.withPresentation(remote: Boolean, claimed: Boolean, metadata: JsonObject?) = copy(
        status = when {
            remote && claimed -> WalletIssuanceContinuationStatus.REMOTE_OUTCOME_UNCERTAIN
            remote -> WalletIssuanceContinuationStatus.AWAITING_ISSUER
            claimed -> WalletIssuanceContinuationStatus.STORAGE_OUTCOME_UNCERTAIN
            else -> WalletIssuanceContinuationStatus.AWAITING_LOCAL_SAVE
        },
        displayMetadataJson = metadata?.toString(),
    )

    private fun JsonObject.displayMetadata(): JsonObject? =
        JsonObject(filterKeys { it in setOf("issuerDisplay", "credentialDisplay", "credentialClaims") }).takeIf { it.isNotEmpty() }

    // A retained local response can contain multiple kinds. Do not attribute the first one's art to all of them.
    private fun List<StoredCredential>.commonDisplayMetadata(): JsonObject? =
        map { it.metadata?.displayMetadata() }.distinct().singleOrNull()

    /**
     * Polls one deferred result, or finishes saving an already received response.
     * Storage callbacks apply only to credentials not already committed by an earlier attempt.
     */
    suspend fun resumeDeferred(deferredCredentialId: String): WalletIssuanceOutcome =
        resumeDeferred(deferredCredentialId, beforeCredentialsStored = {}, onCredentialStored = {})

    /** Resumes retained work with callbacks for newly committed credentials. */
    suspend fun resumeDeferred(
        deferredCredentialId: String,
        beforeCredentialsStored: suspend (Int) -> Unit = {},
        onCredentialStored: suspend (StoredCredential) -> Unit = {},
    ): WalletIssuanceOutcome {
        if (!mutex.withLock { !runtime.closed && pollingDeferred.add(deferredCredentialId) }) return invalidSession(deferredCredentialId)
        try {
            return resumeDeferredClaimed(deferredCredentialId, beforeCredentialsStored, onCredentialStored).also {
                if (it is WalletIssuanceOutcome.Stored) emitEvent(WalletSessionEvent.issuance_completed)
            }
        } finally {
            withContext(NonCancellable) { mutex.withLock { pollingDeferred.remove(deferredCredentialId) } }
        }
    }

    private suspend fun resumeDeferredClaimed(
        id: String,
        beforeCredentialsStored: suspend (Int) -> Unit,
        onCredentialStored: suspend (StoredCredential) -> Unit,
    ): WalletIssuanceOutcome {
        var record = try {
            loadDeferred(id)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.error { "Could not load issuance continuation (${error::class.simpleName})" }
            return failed(id, WalletIssuanceErrorCode.STORAGE)
        } ?: return invalidSession(id)
        // Observing another writer must never enter cleanup that can release its claim.
        if (record.claimed) when (val content = record.content) {
            is DeferredContent.Remote -> return failed(record.sessionId,
                WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN, deferredCredentials = listOf(record.public))
            is DeferredContent.Received -> {
                val committedIds = try {
                    content.credentials.filter {
                        wallet.findCredential(it.id) != null
                    }.map { it.id }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    log.error { "Could not check stored credentials for issuance session (${error::class.simpleName})" }
                    return failed(record.sessionId, WalletIssuanceErrorCode.STORAGE,
                        deferredCredentials = listOf(record.public))
                }
                return failed(record.sessionId, WalletIssuanceErrorCode.STORAGE_OUTCOME_UNCERTAIN,
                    committedIds, listOf(record.public))
            }
        }
        val storedIds = mutableListOf<String>()
        var stage = WalletIssuanceErrorCode.NETWORK
        return try {
            val remote = record.content as? DeferredContent.Remote
            if (remote != null) {
                val request = remote.request
                val current = nowEpochMilliseconds()
                if (current < request.nextPollAtEpochMilliseconds) {
                    val remaining = (Instant.fromEpochMilliseconds(request.nextPollAtEpochMilliseconds) -
                        Instant.fromEpochMilliseconds(current)).inWholeMilliseconds
                    val seconds = remaining / 1000 + if (remaining % 1000 == 0L) 0 else 1
                    return WalletIssuanceOutcome.Deferred(record.sessionId, emptyList(),
                        listOf(WalletDeferredCredential(record.public.copy(intervalSeconds = seconds))))
                }
                // Claim before contacting the issuer. A lost response must never become an automatic repoll.
                val claimed = record.copy(claimed = true)
                retainDeferred(claimed, preserveOnFailure = false)
                record = claimed
                val deferredPayload = buildJsonObject { put("transaction_id", request.transactionId) }
                // Reuse the metadata resolved when the session started. A fresh fetch would drop the
                // original Accept-Language and can change the negotiated encryption profile.
                val issuerMetadata = request.issuerMetadataJson?.let { encoded ->
                    json.decodeFromString<CredentialIssuerMetadata>(encoded)
                } ?: request.credentialIssuer?.let { issuer ->
                    IssuerMetadataResolver(httpClient).resolveCredentialIssuerMetadata(issuer).metadata
                }
                val preparedRequest = try {
                    CredentialEncryption.prepare(deferredPayload, issuerMetadata)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    throw IssuanceStageException(WalletIssuanceErrorCode.PROTOCOL, error)
                }
                val response = postProtected(
                    endpoint = request.endpoint, accessToken = request.accessToken, tokenType = request.tokenType,
                    dpop = request.dpop, keyMaterial = request.keyMaterial, dpopNonce = request.dpopNonce,
                    body = preparedRequest.body, contentType = preparedRequest.contentType,
                )
                ensureContinuationOwned(record.persistedSnapshot)
                val updatedRequest = request.copy(dpopNonce = response.dpopNonce)
                record = record.copy(content = DeferredContent.Remote(updatedRequest))
                stage = WalletIssuanceErrorCode.PROTOCOL
                val legacyPending = response.response.status == HttpStatusCode.BadRequest && response.oauthError == "issuance_pending"
                if (response.response.status == HttpStatusCode.Accepted || legacyPending) {
                    val pendingBody = response.response.credentialResponse(preparedRequest.responseDecryptionKey, legacyPending)
                    val pending = if (legacyPending) pendingBody.validateLegacyDeferredPendingResponse(request.transactionId)
                        else pendingBody.validateCredentialResponse(response.response.status.value, request.transactionId)
                    record = record.copy(
                        public = record.public.copy(intervalSeconds = pending.interval),
                        content = DeferredContent.Remote(updatedRequest.copy(
                            nextPollAtEpochMilliseconds = nextDeferredPoll(requireNotNull(pending.interval)))),
                        claimed = false,
                    )
                    retainDeferred(record)
                    return WalletIssuanceOutcome.Deferred(record.sessionId, emptyList(), listOf(WalletDeferredCredential(record.public)))
                }
                if (response.response.status != HttpStatusCode.OK) {
                    // An explicit terminal denial consumes the continuation; transient failures retain it.
                    val terminal = response.oauthError in setOf("invalid_transaction_id", "credential_request_denied", "invalid_token")
                    record = record.copy(claimed = false)
                    if (terminal) removeDeferred(record) else retainDeferred(record)
                    return failed(record.sessionId, WalletIssuanceErrorCode.ISSUER_RESPONSE,
                        deferredCredentials = if (terminal) emptyList() else listOf(record.public))
                }
                val issued = response.response.credentialResponse(preparedRequest.responseDecryptionKey, legacyPending = false)
                    .validateCredentialResponse(response.response.status.value, request.transactionId)
                val credentials = requireNotNull(issued.credentials)
                val configured = request.validation as? DeferredResponseValidation.Configured
                // 1.1.0 stored one key for the whole returned array, without configuration/proof metadata.
                // Preserve that contract, but still reject any explicit binding to a different public key.
                val bindings = if (request.validation is DeferredResponseValidation.ReleasedSingleKey)
                    List(credentials.size) { request.bindings.single() } else request.bindings
                val prepared = try {
                    wallet.prepareIssuedCredentials(credentials.map {
                        val value = it.credential
                        if (value is JsonPrimitive) value.content else value.toString()
                    }, bindings, request.label, request.metadata, configured?.proofRequired ?: false,
                        expectedConfiguration = configured?.configuration, typeMetadataHttpClient = httpClient, credentialIssuer = request.credentialIssuer)
                } catch (error: IssuerNotTrustedException) {
                    // The issuer has answered its transaction and the wallet refused it, so nothing is left to poll.
                    // Remove the continuation first: only its owner may tell the issuer that the credential failed.
                    removeDeferred(record)
                    deliverCredentialNotification(httpClient, record.copy(notificationId = issued.notificationId).notificationTarget(),
                        NotificationEvent.CREDENTIAL_FAILURE)
                    return failed(record.sessionId, error.errorCode())
                }
                record = record.copy(
                    content = DeferredContent.Received(prepared),
                    claimed = false,
                    public = record.public.copy(intervalSeconds = null),
                    notificationEndpoint = request.notificationEndpoint,
                    notificationId = issued.notificationId,
                    accessToken = request.accessToken,
                    tokenType = request.tokenType,
                    dpop = request.dpop,
                    keyMaterial = request.keyMaterial,
                )
            }
            stage = WalletIssuanceErrorCode.STORAGE
            // Claim local writes before touching the credential store or quota callbacks. The received
            // response and stable IDs are checkpointed with the claim, without an unowned interval.
            val received = record.content as DeferredContent.Received
            record = record.copy(claimed = true)
            retainDeferred(record)
            currentCoroutineContext().ensureActive()
            wallet.receiptTrust?.let { policy -> received.credentials.forEach { policy.verify(it.receiptOrigin(), it.credential) } }
            val pendingWrites = mutableListOf<StoredCredential>()
            for (credential in received.credentials) {
                if (wallet.findCredential(credential.id) == null) pendingWrites += credential
                else storedIds += credential.id
            }
            val notificationTarget = record.notificationTarget()
            var runningStorageObserver = false
            try {
                if (pendingWrites.isNotEmpty()) {
                    ensureContinuationOwned(record.persistedSnapshot)
                    beforeCredentialsStored(pendingWrites.size)
                }
                for (credential in pendingWrites) {
                    currentCoroutineContext().ensureActive()
                    ensureContinuationOwned(record.persistedSnapshot)
                    wallet.addCredential(credential)
                    storedIds += credential.id
                    ensureContinuationOwned(record.persistedSnapshot)
                    emitEvent(WalletSessionEvent.issuance_credential_stored)
                    runningStorageObserver = true
                    onCredentialStored(credential)
                    runningStorageObserver = false
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val event = when {
                    !runningStorageObserver -> NotificationEvent.CREDENTIAL_FAILURE
                    storedIds.size == received.credentials.size -> NotificationEvent.CREDENTIAL_ACCEPTED
                    // A partially stored batch interrupted by a callback can still finish on resume.
                    else -> null
                }
                if (event != null) deliverCredentialNotification(httpClient, notificationTarget, event)
                throw error
            }
            deliverCredentialNotification(httpClient, notificationTarget, NotificationEvent.CREDENTIAL_ACCEPTED)
            removeDeferred(record)
            WalletIssuanceOutcome.Stored(record.sessionId, storedIds)
        } catch (error: CredentialReceiptTrustException) {
            removeDeferred(record)
            failed(record.sessionId, WalletIssuanceErrorCode.ISSUER_RESPONSE, storedIds, receiptFailure = error)
        } catch (error: CancellationException) {
            retainInterruptedDeferred(record)
            throw error
        } catch (error: Exception) {
            val errorCode = (error as? IssuanceStageException)?.code ?: stage
            if (errorCode == WalletIssuanceErrorCode.STORAGE) {
                log.error { "Could not store issued credentials for issuance session (${error::class.simpleName})" }
            }
            retainInterruptedDeferred(record)
            val code = if (errorCode == WalletIssuanceErrorCode.NETWORK && record.claimed && record.content is DeferredContent.Remote)
                WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN else errorCode
            failed(record.sessionId, code,
                storedIds, if (code == WalletIssuanceErrorCode.INVALID_SESSION) emptyList() else listOf(record.public))
        }
    }

    private suspend fun retainInterruptedDeferred(record: DeferredRecord) {
        // A returned/throwing local write is finished. Keep the prepared response for replay with the
        // same IDs. A lost remote response remains claimed because its issuer side effect is unknown.
        val retained = if (record.claimed && record.content is DeferredContent.Received)
            record.copy(claimed = false) else record
        withContext(NonCancellable) {
            try {
                retainDeferred(retained)
            } catch (_: Exception) {
                // retainDeferred preserves the response in the owning runtime if checkpointing fails.
            }
        }
    }

    private fun DeferredRecord.notificationTarget() = IssuerNotificationTarget(
        notificationEndpoint = notificationEndpoint ?: (content as? DeferredContent.Remote)?.request?.notificationEndpoint,
        notificationId = notificationId,
        accessToken = accessToken
            ?: (content as? DeferredContent.Remote)?.request?.accessToken
            ?: "",
        tokenType = tokenType
            ?: (content as? DeferredContent.Remote)?.request?.tokenType
            ?: "Bearer",
        dpopProofFactory = (keyMaterial ?: (content as? DeferredContent.Remote)?.request?.keyMaterial)?.let { material ->
            dpopProofFactoryFor(
                tokenType = tokenType ?: (content as? DeferredContent.Remote)?.request?.tokenType ?: "Bearer",
                dpopAlgorithms = dpop ?: (content as? DeferredContent.Remote)?.request?.dpop,
                keyMaterial = material,
                accessToken = accessToken ?: (content as? DeferredContent.Remote)?.request?.accessToken ?: "",
            )
        },
    )

    private suspend fun ensureContinuationOwned(expected: WalletIssuanceSessionRecord?) {
        ensureOpen()
        if (expected != null && sessionStore?.get(expected.id) != expected) {
            throw IssuanceStageException(WalletIssuanceErrorCode.INVALID_SESSION)
        }
    }

    private suspend fun complete(
        active: ActiveSession,
        retryTokenRejection: Boolean = false,
        obtainToken: (suspend () -> TokenRequestBuilder.TokenResponse)? = null,
    ): WalletIssuanceOutcome {
        val pending = active.pendingProof
        val storedIds = pending?.storedIds.orEmpty().toMutableList()
        val deferredResults = mutableListOf<WalletIssuanceContinuation>()
        return try {
            val advertisedDpop = active.dpopAlgorithms()
            val token = pending?.token ?: checkNotNull(obtainToken).invoke()
            val dpop = dpopAlgorithmsForToken(token.token_type, advertisedDpop)
            val deadline = pending?.expiresAt ?: minOf(
                active.expiresAtEpochMilliseconds,
                (now() + minOf(sessionPolicy.reviewTtl, token.expires_in?.seconds ?: sessionPolicy.reviewTtl)).toEpochMilliseconds(),
            )
            if (pending == null) emitEvent(WalletSessionEvent.issuance_token_obtained)
            try {
                issueCredentials(active, token, dpop, storedIds, deferredResults)
            } catch (dismissed: SigningDismissed) {
                val proof = PendingIssuanceProof(token.copy(refresh_token = null), active.tokenRequestAnonymous,
                    deadline, dismissed.failure.target, storedIds.toList(), deferredResults.map { it.id })
                val retained = retainProof(active, proof)
                return failed(active.public.id, WalletIssuanceErrorCode.CRYPTO, storedIds, deferredResults,
                    dismissed.failure, retry = IssuanceRetry.SIGNING.takeIf { retained },
                    message = "Signing approval was not completed. Approve signing to continue this issuance.".takeIf { retained })
            }
            removeSession(active.public.id)
            if (deferredResults.any { it.credentialConfigurationId == null }) {
                return failed(active.public.id, WalletIssuanceErrorCode.STORAGE, storedIds, deferredResults,
                    message = "Could not confirm an earlier delivery. Refresh pending credentials to check its status.")
            }
            if (deferredResults.isNotEmpty()) {
                WalletIssuanceOutcome.Deferred(active.public.id, storedIds, deferredResults.map(::WalletDeferredCredential))
            } else {
                emitEvent(WalletSessionEvent.issuance_completed)
                WalletIssuanceOutcome.Stored(active.public.id, storedIds)
            }
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                removeSession(active.public.id)
            }
            throw error
        } catch (error: TokenRequestException) {
            log.warn {
                "Issuance token request failed: status=${error.statusCode}, " +
                        "grant=${active.public.offer.grant}, " +
                        "dpopAdvertised=${active.dpopAlgorithms() != null}"

            }
            val code = if (error.statusCode == 0) WalletIssuanceErrorCode.NETWORK else WalletIssuanceErrorCode.ISSUER_RESPONSE
            if (retryTokenRejection && storedIds.isEmpty() && error.oauthError == "invalid_grant") {
                restoreOfferAfterFailure(active, code)
            } else {
                val providerRequired = error.oauthError == "invalid_client" && attestationAssembler == null &&
                    active.resolved.authorizationServerMetadata.tokenEndpointAuthMethodsSupported
                        ?.singleOrNull() == ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH &&
                    parseManualClientAttestationHeaders(active.request.tokenRequestHeaders) == null
                failAndRemove(active, code, storedIds,
                    message = WALLET_PROVIDER_REQUIRED_RECOVERY.takeIf { providerRequired })
            }
        } catch (error: WalletProviderAuthenticationException) {
            failAndRemove(active, WalletIssuanceErrorCode.AUTHORIZATION_FAILED, storedIds, deferredResults,
                message = error.message)
        } catch (error: IssuanceStageException) {
            failAndRemove(active, error.code, storedIds, deferredResults, error.failure, error.receiptFailure)
        } catch (_: IllegalArgumentException) {
            failAndRemove(active, WalletIssuanceErrorCode.PROTOCOL, storedIds, deferredResults)
        } catch (_: Exception) {
            failAndRemove(active, WalletIssuanceErrorCode.ISSUER_RESPONSE, storedIds, deferredResults)
        }
    }

    private suspend fun remainingDeliveries(ids: List<String>): List<WalletIssuanceContinuation> =
        ids.mapNotNull { id ->
            try {
                val cached = mutex.withLock { deferred[id] }
                val persisted = sessionStore?.get(deferredRecordId(id))
                when {
                    cached != null && (!cached.persistable || sessionStore == null || cached.persistedSnapshot == persisted) -> cached.public
                    persisted != null -> decodePersistedDeferred(persisted).public
                    else -> null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                log.warn { "Could not read an earlier deferred delivery for the issuance receipt" }
                WalletIssuanceContinuation(id)
            }
        }

    private class SigningDismissed(val failure: CredentialIssuanceFailure) : Exception()

    private fun <T> PendingIssuanceProof.remainingSelections(
        selections: List<T>, metadata: CredentialIssuerMetadata, selection: (T) -> WalletCredentialSelection,
    ): List<T> {
        val first = selections.indexOfFirst { selection(it).includes(target) }
        require(first >= 0) { "Signing target is outside the accepted selection" }
        val remaining = selections.drop(first)
        val granted = CredentialRequestBuilder.resolveTargets(metadata,
            remaining.map { selection(it).credentialConfigurationId }.distinct(), token.authorization_details, token.scope)
        require(target in granted) { "Signing target is outside the grant" }
        return remaining.filter { granted.any(selection(it)::includes) }
    }

    private suspend fun retainProof(active: ActiveSession, proof: PendingIssuanceProof): Boolean {
        if (proof.expiresAt <= nowEpochMilliseconds()) {
            invalidateActiveSessionBestEffort(active.public.id, active)
            return false
        }
        return try {
            mutex.withLock {
                if (sessions[active.public.id] !== active || active.state != SessionState.PROCESSING) return@withLock false
                val awaiting = active.copy(state = SessionState.AWAITING_SIGNATURE, pendingProof = proof,
                    selections = proof.remainingSelections(requireNotNull(active.selections), active.resolved.issuerMetadata.metadata) { it.selection },
                    authorization = null, expiresAtEpochMilliseconds = proof.expiresAt)
                persistActive(awaiting)
                sessions[active.public.id] = awaiting
                true
            }
        } catch (cancelled: CancellationException) {
            invalidateActiveSessionBestEffort(active.public.id, active)
            throw cancelled
        } catch (_: Exception) {
            invalidateActiveSessionBestEffort(active.public.id, active)
            false
        }
    }

    private suspend fun issueCredentials(
        active: ActiveSession,
        token: TokenRequestBuilder.TokenResponse,
        dpopAlgorithms: Set<String>?,
        storedIds: MutableList<String>,
        deferredResults: MutableList<WalletIssuanceContinuation>,
    ) {
        val metadata = active.resolved.issuerMetadata.metadata
        val targets = grantedCredentialSelections(metadata, requireNotNull(active.selections), token.authorization_details, token.scope)
        val startIndex = active.pendingProof?.target?.let { target -> targets.indexOfFirst { it.target == target } } ?: 0
        require(startIndex in targets.indices)
        try {
            executeCredentialTargets(
                wallet, httpClient, metadata,
                targets.drop(startIndex),
                CredentialIssuanceAccess(token.access_token, active.keyMaterial, dpopAlgorithms,
                    active.clientId.takeUnless { active.tokenRequestAnonymous },
                    walletClientId = active.clientId),
                sessions = this, sessionId = active.public.id,
                labelFor = { active.public.offer.credentialName(it) },
                ensureOwned = { ensureContinuationOwned(active.persistedSnapshot) },
                onEvent = ::emitEvent,
                onCredentialStored = { storedIds += it.id },
                onDeferredCredential = { deferredResults += WalletIssuanceContinuation(
                    requireNotNull(it.deferredCredentialId), it.credentialConfigurationId, it.intervalSeconds, it.credentialIdentifier) },
            )
        } catch (error: CredentialIssuanceException) {
            error.storageOutcome?.let { deferredResults += it.deferredCredentials }
            val cause = error.cause
            if (error.failure.stage == CredentialIssuanceStage.PROOF &&
                cause is KeyUseAuthorizationException && cause.failure == KeyUseAuthorizationFailure.AuthorizationNotCompleted) {
                throw SigningDismissed(error.failure)
            }
            val code = error.storageOutcome?.error?.code ?: (cause as? IssuanceStageException)?.code ?: when {
                cause is NonceRequestException -> when (cause.error) {
                    NonceRequestError.INVALID_ENDPOINT -> WalletIssuanceErrorCode.ISSUER_METADATA
                    NonceRequestError.NETWORK -> WalletIssuanceErrorCode.NETWORK
                    NonceRequestError.ISSUER_RESPONSE -> WalletIssuanceErrorCode.ISSUER_RESPONSE
                    NonceRequestError.INVALID_RESPONSE -> WalletIssuanceErrorCode.PROTOCOL
                }
                cause is IssuerNotTrustedException -> cause.errorCode()
                error.failure.stage == CredentialIssuanceStage.PROOF -> WalletIssuanceErrorCode.CRYPTO
                cause is CredentialReceiptTrustException || cause is CredentialEndpointException -> WalletIssuanceErrorCode.ISSUER_RESPONSE
                cause is IllegalArgumentException || error.failure.stage == CredentialIssuanceStage.RESPONSE -> WalletIssuanceErrorCode.PROTOCOL
                error.failure.stage == CredentialIssuanceStage.STORAGE -> WalletIssuanceErrorCode.STORAGE
                else -> WalletIssuanceErrorCode.NETWORK
            }
            // Credential storage failures are already logged when converted to an outcome.
            if (code == WalletIssuanceErrorCode.STORAGE && error.storageOutcome == null) {
                log.error { "Could not store issuance progress for session (${error::class.simpleName})" }
            }
            throw IssuanceStageException(code, error, error.failure, cause as? CredentialReceiptTrustException)
        }
    }

    private suspend fun tokenForPreAuthorized(
        active: ActiveSession,
        preAuthorizedCode: String,
        transactionCode: String?,
    ): TokenRequestBuilder.TokenResponse {
        val metadata = active.resolved.authorizationServerMetadata
        val tokenEndpoint = requireNotNull(metadata.tokenEndpoint) { "Authorization server has no token endpoint" }
        val attestationJwt = if (parseManualClientAttestationHeaders(active.request.tokenRequestHeaders) == null) {
            obtainAttestationJwt(active)
        } else null
        val anonymous = metadata.preAuthorizedGrantAnonymousAccessSupported == true &&
            active.request.tokenRequestHeaders.isEmpty() && attestationJwt == null
        active.tokenRequestAnonymous = anonymous
        val token = TokenRequestBuilder.forPreAuthorizedGrant(active.clientId, httpClient).exchangePreAuthorizedCode(
            tokenEndpoint = tokenEndpoint,
            preAuthorizedCode = preAuthorizedCode,
            txCode = transactionCode,
            additionalParameters = CredentialRequestBuilder.preAuthorizedTokenParameters(
                active.resolved.issuerMetadata.metadata,
                requireNotNull(active.selections).map { it.selection.credentialConfigurationId },
                metadata,
            ),
            additionalHeaders = active.request.tokenRequestHeaders,
            attestationHeadersFactory = attestationJwt?.let { reusableAttestationJwt ->
                { buildAttestationHeaders(active, reusableAttestationJwt) }
            },
            anonymous = anonymous,
            dpopProofFactory = active.dpopFactory(),
            onResponseHeaders = { headers ->
                rememberAttestationChallenge(
                    active,
                    headers,
                )
            },
        )
        return token
    }

    private suspend fun tokenForAuthorizationCode(
        active: ActiveSession,
        code: String,
        codeVerifier: String,
    ): TokenRequestBuilder.TokenResponse {
        val metadata = active.resolved.authorizationServerMetadata
        val tokenEndpoint = requireNotNull(metadata.tokenEndpoint) { "Authorization server has no token endpoint" }
        val attestationJwt = if (parseManualClientAttestationHeaders(active.request.tokenRequestHeaders) == null) {
            obtainAttestationJwt(active)
        } else null
        active.tokenRequestAnonymous = false
        val token = TokenRequestBuilder(active.clientConfiguration(), httpClient).exchangeAuthorizationCode(
            tokenEndpoint = tokenEndpoint,
            code = code,
            codeVerifier = codeVerifier,
            additionalHeaders = active.request.tokenRequestHeaders,
            attestationHeadersFactory = attestationJwt?.let { reusableAttestationJwt ->
                { buildAttestationHeaders(active, reusableAttestationJwt) }
            },
            dpopProofFactory = active.dpopFactory(),
            onResponseHeaders = { headers ->
                rememberAttestationChallenge(
                    active,
                    headers,
                )
            },
        )
        return token
    }

    /**
     * Advertised DPoP algorithms, without checking that the wallet key can sign them.
     *
     * Deliberately unlike [usableDpopAlgorithms], which the server-side [WalletIssuanceHandler] uses
     * to fall back to a Bearer token. A session wallet's key is fixed instance material, so an issuer
     * demanding algorithms it cannot produce is a misconfiguration worth surfacing rather than
     * silently downgrading the security posture the wallet was built for. `dpopFactory` therefore
     * raises `WalletIssuanceErrorCode.CRYPTO` before any token request is attempted - asserted by
     * `unsupportedDpopKeyInPreAuthorizedGrantFailsAsCryptoBeforeTokenRequest`.
     */
    private fun ActiveSession.dpopAlgorithms(): Set<String>? =
        resolved.authorizationServerMetadata.dpopSigningAlgorithms()

    private fun ActiveSession.dpopFactory(): DPoPProofFactory? =
        dpopAlgorithms()?.let { algorithms ->
            { endpoint: String, nonce: String? ->
                try {
                    buildDpopProof(
                        keyMaterial = keyMaterial,
                        algorithms = algorithms,
                        endpoint = endpoint,
                        nonce = nonce ?: authorizationServerDpopNonce,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    throw IssuanceStageException(WalletIssuanceErrorCode.CRYPTO, error)
                }
            }
        }

    private val ActiveSession.hasFixedHolders: Boolean
        get() = optInHolderDids && selections != null

    private fun recordReview(
        active: ActiveSession,
        reviewed: List<ReviewedCredentialSelection>?,
        hasPreparation: Boolean,
    ) {
        if (!optInHolderDids) return
        if (active.hasFixedHolders) {
            if (reviewed != active.reviewedSelections || reviewed == null && hasPreparation) {
                throw InvalidIssuanceHolder("Retry with the accepted credentials or start a new offer to change them.")
            }
            return
        }
        if (!hasPreparation && (active.reviewedSelections != null || active.public.offer.credentials.size != 1)) {
            throw InvalidIssuanceHolder("Specify which credentials to accept from this offer.")
        }
        active.reviewedSelections = reviewed
    }

    private suspend fun acceptSelections(
        active: ActiveSession,
        prepare: PrepareCredentials?,
    ) {
        if (active.hasFixedHolders) return
        val credentials = prepare?.invoke(active.toBatchSession(), active.selections?.map { it.selection })
        val did = active.request.did ?: if (optInHolderDids) wallet.defaultDid() else null
        active.selections = wallet.resolveCredentialSelections(credentials,
            active.resolved.offeredCredentials.map { it.credentialConfigurationId },
            active.resolved.issuerMetadata.metadata, active.keyMaterial, did)
    }

    @Serializable
    private data class PersistedHolderBinding(val keyId: String?, val did: String?, val publicJwk: String)
    @Serializable
    private data class PersistedCredentialSelection(
        val selection: WalletCredentialSelection,
        val bindings: List<PersistedHolderBinding>,
    )
    private suspend fun persistBindings(bindings: List<ResolvedCredentialHolderBinding>): List<PersistedHolderBinding> =
        bindings.map { PersistedHolderBinding(it.material.keyId, it.did, it.material.exportPublicJwkObject().toString()) }
    private suspend fun restoreBindings(bindings: List<PersistedHolderBinding>): List<ResolvedCredentialHolderBinding> =
        bindings.map { ResolvedCredentialHolderBinding(resolvePersistedKeyMaterial(it.keyId, it.publicJwk), it.did) }

    private suspend fun buildAuthorization(active: ActiveSession): AuthorizationState {
        val resolved = active.resolved
        val client = active.clientConfiguration()
        val keyMaterial = active.keyMaterial
        val metadata = resolved.authorizationServerMetadata
        val endpoint = requireNotNull(metadata.authorizationEndpoint) {
            "Authorization server has no authorization endpoint"
        }
        val builder = AuthorizationRequestBuilder(client)
        val credentialConfigurationIds = requireNotNull(active.selections).map { it.selection.credentialConfigurationId }.distinct()
        val issuerState = resolved.offer?.grants?.authorizationCode?.issuerState
        val parEndpoint = metadata.pushedAuthorizationRequestEndpoint
        require(metadata.requirePushedAuthorizationRequests != true || parEndpoint != null) {
            "Authorization server requires PAR but does not advertise an endpoint"
        }
        val dpopJkt = dpopAlgorithmsForAuthorization(metadata, keyMaterial)?.let {
            keyMaterial.jwkThumbprint()
        }

        if (parEndpoint != null) {
            val pushed = builder.buildPushedAuthorizationRequestStateForCredentialConfigurations(
                credentialConfigurationIds = credentialConfigurationIds,
                credentialIssuerLocations = resolved.issuerMetadata.metadata.authorizationServers?.takeIf { it.isNotEmpty() }
                    ?.let { listOf(resolved.issuerMetadata.metadata.credentialIssuer) },
                scope = CredentialRequestBuilder.authorizationScope(resolved.issuerMetadata.metadata, credentialConfigurationIds, metadata),
                issuerState = issuerState,
                usePKCE = true,
                metadata = metadata,
                redirectUri = client.primaryRedirectUri,
                dpopJkt = dpopJkt,
            )
            val attestationJwt = obtainAttestationJwt(active)
            val par = PushedAuthorizationRequestExecutor.execute(
                httpClient = httpClient,
                parEndpoint = parEndpoint,
                parameters = pushed.parameters,
                attestationHeadersFactory = attestationJwt?.let { reusableAttestationJwt ->
                    { buildAttestationHeaders(active, reusableAttestationJwt) }
                },
                onResponseHeaders = { headers ->
                    rememberAttestationChallenge(
                        active,
                        headers,
                    )
                },
            )
            val browserUrl = URLBuilder(endpoint).apply {
                parameters.append("client_id", client.clientId)
                parameters.append("request_uri", par.requestUri)
            }.buildString()
            val pkce = requireNotNull(pushed.pkceData)
            return AuthorizationState(
                public = WalletIssuanceAuthorization(
                    url = browserUrl,
                    state = pushed.state,
                    redirectUri = client.primaryRedirectUri,
                    pkce = WalletIssuancePkceState(
                        codeChallenge = pkce.codeChallenge,
                        codeChallengeMethod = pkce.codeChallengeMethod.value,
                    ),
                    pushedAuthorizationRequestUsed = true,
                    requestUriExpiresAtEpochMilliseconds = nowEpochMilliseconds() +
                            par.expiresIn * 1000L,
                ),
                pkce = pkce,
            )
        }

        val direct = builder.buildAuthorizationRequestForCredentialConfigurations(
            authorizationEndpoint = endpoint,
            credentialConfigurationIds = credentialConfigurationIds,
            credentialIssuerLocations = resolved.issuerMetadata.metadata.authorizationServers?.takeIf { it.isNotEmpty() }
                ?.let { listOf(resolved.issuerMetadata.metadata.credentialIssuer) },
            scope = CredentialRequestBuilder.authorizationScope(resolved.issuerMetadata.metadata, credentialConfigurationIds, metadata),
            issuerState = issuerState,
            usePKCE = true,
            metadata = metadata,
            redirectUri = client.primaryRedirectUri,
            dpopJkt = dpopJkt,
        )
        val pkce = requireNotNull(direct.pkceData)
        return AuthorizationState(
            public = WalletIssuanceAuthorization(
                url = direct.url,
                state = direct.state,
                redirectUri = client.primaryRedirectUri,
                pkce = WalletIssuancePkceState(
                    codeChallenge = pkce.codeChallenge,
                    codeChallengeMethod = pkce.codeChallengeMethod.value,
                ),
                pushedAuthorizationRequestUsed = false,
                requestUriExpiresAtEpochMilliseconds = null,
            ),
            pkce = pkce,
        )
    }

    private suspend fun dpopAlgorithmsForAuthorization(
        metadata: AuthorizationServerMetadata,
        keyMaterial: WalletKeyStoreEntry,
    ): Set<String>? {
        val algorithms = metadata.dpopSigningAlgValuesSupported
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        keyMaterial.requireCrypto2SigningKey().selectJwsAlgorithm(algorithms)
        return algorithms
    }

    private suspend fun resolve(
        request: WalletIssuanceOfferRequest,
        preferredLocales: List<String>,
        keyMaterial: WalletKeyStoreEntry,
    ): ResolvedOffer {
        val offer = if (request.credentialIssuer != null) null else if (request.offerJson != null) {
            val inline = json.decodeFromString<CredentialOffer>(request.offerJson.toString())
            CredentialOfferResolver(httpClient).resolveCredentialOffer(inline, null)
        } else {
            val parsed = CredentialOfferParser.parseCredentialOfferUrl(request.getEffectiveOfferString())
            CredentialOfferResolver(httpClient).resolveCredentialOffer(parsed.credentialOffer, parsed.credentialOfferUri)
        }
        val resolver = IssuerMetadataResolver(httpClient, metadataTrustResolver)
        // Operational metadata is always resolved from issuer-derived well-known endpoints.
        // Unrecognized offer parameters are caller-controlled and must not select network
        // endpoints for issuance.
        val issuerMetadata = resolver.resolveCredentialIssuerMetadata(
            credentialIssuerUrl = request.credentialIssuer ?: requireNotNull(offer).credentialIssuer,
            preferredLocales = preferredLocales,
        )
        require(issuerMetadata.metadata.credentialIssuer == (request.credentialIssuer ?: requireNotNull(offer).credentialIssuer)) {
            "Credential issuer metadata identifier does not match the offer"
        }
        val (grant, asResolution) = resolveGrant(offer, issuerMetadata.metadata, resolver)
        val authorizationServerMetadata = asResolution.metadata

        val offered = if (offer != null) OfferedCredentialResolver.resolveOfferedCredentials(offer, issuerMetadata.metadata)
            else requireNotNull(request.credentialConfigurationIds).map {
                OfferedCredentialResolver.ResolvedCredentialOffer(it, issuerMetadata.metadata.credentialConfigurationsSupported.getValue(it))
            }
        require(offered.isNotEmpty()) { "Credential offer resolved no supported credentials" }
        return ResolvedOffer(offer, issuerMetadata, authorizationServerMetadata, offered, grant, asResolution.headers)
    }

    private suspend fun resolveGrant(
        offer: CredentialOffer?,
        issuerMetadata: CredentialIssuerMetadata,
        resolver: IssuerMetadataResolver,
    ): Pair<WalletIssuanceGrant, ResolvedAuthorizationServerMetadata> {
        val offered = offer?.getGrantTypes().orEmpty()
        // A pre-authorized exchange needs a code from the offer. Discovery alone cannot supply one.
        val candidates = offered.ifEmpty { listOf(GrantType.AuthorizationCode) }
        val resolvedServers = mutableMapOf<String, ResolvedAuthorizationServerMetadata>()
        for (candidate in candidates) {
            val grant = if (candidate == GrantType.AuthorizationCode) WalletIssuanceGrant.AUTHORIZATION_CODE
                else WalletIssuanceGrant.PRE_AUTHORIZED_CODE
            for (server in grantServers(offer, grant, issuerMetadata)) {
                val resolution = resolvedServers.getOrPut(server) {
                    resolver.resolveAuthorizationServerMetadataDetailed(server).also {
                        require(it.metadata.issuer == server) { "Authorization server metadata issuer does not match the selected server" }
                    }
                }
                // Retain explicit single-grant interoperability when servers omit their grant advertisement.
                if (offered.size == 1 || (resolution.metadata.grantTypesSupported?.contains(candidate.value) != false &&
                        (grant != WalletIssuanceGrant.AUTHORIZATION_CODE || resolution.metadata.authorizationEndpoint != null))) {
                    return grant to resolution
                }
            }
        }
        error("No usable issuance grant is supported by the advertised authorization servers")
    }

    private fun grantServers(
        offer: CredentialOffer?, grant: WalletIssuanceGrant, issuerMetadata: CredentialIssuerMetadata,
    ): List<String> {
        val declared = issuerMetadata.authorizationServerIssuers()
        val server = when (grant) {
            WalletIssuanceGrant.AUTHORIZATION_CODE -> offer?.grants?.authorizationCode?.authorizationServer
            WalletIssuanceGrant.PRE_AUTHORIZED_CODE -> offer?.grants?.preAuthorizedCode?.authorizationServer
        } ?: return declared.toList()
        require(declared.size > 1 && server in declared) {
            "Offer authorization_server must identify one of multiple declared authorization servers"
        }
        return listOf(server)
    }

    private fun ResolvedOffer.toPreview(preferredLocales: List<String>): WalletIssuanceOfferPreview {
        val issuerDisplay = LocalizedMetadata.select(issuerMetadata.metadata.display, preferredLocales) { it.locale }
        val txCode = offer?.grants?.preAuthorizedCode?.txCode?.takeIf { grant == WalletIssuanceGrant.PRE_AUTHORIZED_CODE }
        return WalletIssuanceOfferPreview(
            grant = grant,

            issuer = WalletIssuanceIssuerPreview(
                identifier = issuerMetadata.metadata.credentialIssuer,
                name = issuerDisplay?.name,
                locale = issuerDisplay?.locale,
                logoUri = issuerDisplay?.logo?.uri,
                logoAltText = issuerDisplay?.logo?.altText,
                metadataProvenance = issuerMetadata.toPreviewProvenance(),
            ),
            credentials = offeredCredentials.map { offered ->
                val display = LocalizedMetadata.select(
                    offered.configuration.credentialMetadata?.display,
                    preferredLocales,
                ) { it.locale }
                WalletIssuanceCredentialPreview(
                    configurationId = offered.credentialConfigurationId,
                    format = offered.configuration.format.value,
                    name = display?.name,
                    descriptionText = display?.description,
                    logoUri = display?.logo?.uri,
                    logoAltText = display?.logo?.altText,
                    backgroundColor = display?.backgroundColor,
                    backgroundImageUri = display?.backgroundImage?.uri,
                    textColor = display?.textColor,
                    vct = offered.configuration.vct,
                    doctype = offered.configuration.doctype,
                )
            },
            transactionCode = txCode?.let {
                WalletIssuanceTransactionCode(it.inputMode, it.length, it.description)
            },
        )
    }

    private fun ResolvedCredentialIssuerMetadata.toPreviewProvenance(): WalletIssuanceMetadataProvenance = when (this) {
        is ResolvedCredentialIssuerMetadata.Unsigned -> WalletIssuanceMetadataProvenance.Unsigned
        is ResolvedCredentialIssuerMetadata.Signed -> WalletIssuanceMetadataProvenance.Signed(
            compactJwt = compactJwt,
            algorithm = signer.algorithm,
            keyId = signer.keyId,
            trustType = signer.trustType,
        )
    }

    private fun WalletIssuanceOfferPreview.credentialName(configurationId: String): String? =
        credentials.firstOrNull { it.configurationId == configurationId }?.name

    private fun publicJwkMatches(first: JsonObject, second: JsonObject): Boolean {
        // Compare RFC JWK public members directly. Platform-backed keys and imported JWKs may
        // calculate thumbprints through different providers even when their public keys are equal.
        val fields = when (first["kty"]?.jsonPrimitive?.contentOrNull) {
            "EC" -> listOf("kty", "crv", "x", "y")
            "RSA" -> listOf("kty", "n", "e")
            "OKP" -> listOf("kty", "crv", "x")
            else -> return false
        }
        return fields.all { field -> first[field] != null && first[field] == second[field] }
    }

    private suspend fun postProtected(
        endpoint: String,
        accessToken: String,
        tokenType: String,
        dpop: Set<String>?,
        keyMaterial: WalletKeyStoreEntry,
        dpopNonce: String?,
        body: String,
        contentType: ContentType = ContentType.Application.Json,
    ): ProtectedResponse {
        var nonce = dpopNonce
        repeat(DPOP_NONCE_ATTEMPTS) { attempt ->
            val proof = try {
                dpop?.let { algorithms ->
                    buildDpopProof(
                        keyMaterial = keyMaterial,
                        algorithms = algorithms,
                        endpoint = endpoint,
                        accessToken = accessToken,
                        nonce = nonce,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw IssuanceStageException(WalletIssuanceErrorCode.CRYPTO, error)
            }
            val response = try {
                httpClient.post(endpoint) {
                    header(HttpHeaders.Authorization, "${authorizationScheme(tokenType)} $accessToken")
                    proof?.let { header(DPOP_HEADER, it) }
                    if (contentType.isApplicationJwt()) acceptCredentialResponse()
                    contentType(contentType)
                    setBody(body)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw IssuanceStageException(WalletIssuanceErrorCode.NETWORK, error)
            }
            val oauthError = response.oauthErrorCode()
            val suppliedNonce = response.headers[DPOP_NONCE_HEADER]
            if (
                attempt == 0 &&
                proof != null &&
                oauthError == USE_DPOP_NONCE &&
                !suppliedNonce.isNullOrBlank()
            ) {
                nonce = suppliedNonce
                return@repeat
            }
            return ProtectedResponse(response, suppliedNonce ?: nonce, oauthError)
        }
        error("DPoP nonce retry exhausted")
    }

    private suspend fun HttpResponse.credentialResponse(
        responseDecryptionKey: Key?,
        legacyPending: Boolean,
    ): CredentialResponse {
        if (responseDecryptionKey != null && !legacyPending && status.isSuccess()) {
            require(contentType().isApplicationJwt()) {
                "Encrypted deferred credential response must use application/jwt"
            }
            return json.decodeFromString(
                CredentialEncryption.decryptResponse(bodyAsText(), responseDecryptionKey),
            )
        }
        return body()
    }

    private suspend fun obtainAttestationJwt(active: ActiveSession): String? {
        val metadata = active.resolved.authorizationServerMetadata
        val assembler = attestationAssembler ?: return null
        if (metadata.tokenEndpointAuthMethodsSupported
                ?.contains(ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH) != true
        ) {
            return null
        }
        val advertisedAttestationAlgorithms = metadata.clientAttestationSigningAlgValuesSupported
        metadata.clientAttestationPopSigningAlgValuesSupported?.let { advertised ->
            require(ClientAttestationSigningAlgorithms.ES256 in advertised) {
                "Authorization server does not advertise a supported client attestation PoP signing algorithm"
            }
        }
        val crypto2Key = active.keyMaterial.requireCrypto2SigningKey()
        return assembler.obtainAttestationJwt(crypto2Key, requireNotNull(active.clientId)).also { attestationJwt ->
            advertisedAttestationAlgorithms?.let { advertised ->
                validateClientAttestationAlgorithm(attestationJwt, advertised)
            }
            emitEvent(WalletSessionEvent.issuance_attestation_obtained)
        }
    }

    private suspend fun buildAttestationHeaders(
        active: ActiveSession,
        attestationJwt: String,
    ): ClientAttestationHeaders {
        val assembler = requireNotNull(attestationAssembler)
        val metadata = active.resolved.authorizationServerMetadata
        val context = challengeContext(active)
        try {
            context.prepare(httpClient, metadata.challengeEndpoint)
            syncFreshness(active, context)
        } catch (error: CancellationException) {
            throw error
        } catch (error: WalletAttestationChallengeRequestException) {
            val code = when (error.error) {
                WalletAttestationChallengeRequestError.INVALID_ENDPOINT -> WalletIssuanceErrorCode.ISSUER_METADATA
                WalletAttestationChallengeRequestError.NETWORK -> WalletIssuanceErrorCode.NETWORK
                WalletAttestationChallengeRequestError.AUTHORIZATION_SERVER_RESPONSE -> WalletIssuanceErrorCode.ISSUER_RESPONSE
                WalletAttestationChallengeRequestError.INVALID_RESPONSE -> WalletIssuanceErrorCode.PROTOCOL
            }
            throw IssuanceStageException(code, error)
        }
        val crypto2Key = active.keyMaterial.requireCrypto2SigningKey()
        val popJwt = assembler.buildPopJwt(crypto2Key, requireNotNull(active.clientId), metadata.issuer, context.challenge)
        return ClientAttestationHeaders(attestationJwt, popJwt)
    }

    private fun validateClientAttestationAlgorithm(jwt: String, advertised: Set<String>) {
        val algorithm = try {
            CompactJws.decodeUnverified(jwt).algorithm.identifier
        } catch (_: Exception) {
            null
        }
        require(!algorithm.isNullOrBlank()) {
            "Wallet Attestation JWT must contain a protected JOSE alg header"
        }
        require(algorithm in advertised) {
            "Authorization server does not advertise the Wallet Attestation JWT algorithm $algorithm"
        }
    }

    private suspend fun challengeContext(active: ActiveSession): ClientAttestationChallengeContext =
        active.challengeContext ?: runtime.challengeContext(
            active.resolved.authorizationServerMetadata.issuer, active.clientId,
            active.keyMaterial.jwkThumbprint(),
            active.attestationChallenge, active.authorizationServerDpopNonce, flowId = active.public.id,
        ).also { active.challengeContext = it }

    private suspend fun syncFreshness(active: ActiveSession, context: ClientAttestationChallengeContext) {
        if (active.attestationChallenge != context.challenge || active.authorizationServerDpopNonce != context.dpopNonce) {
            active.attestationChallenge = context.challenge
            active.authorizationServerDpopNonce = context.dpopNonce
            persistActive(active)
        }
    }

    private suspend fun rememberAttestationChallenge(active: ActiveSession, headers: io.ktor.http.Headers) {
        val context = challengeContext(active)
        context.observe(headers)
        syncFreshness(active, context)
    }

    private fun ActiveSession.clientConfiguration() =
        ClientConfiguration(checkNotNull(clientId), listOf(checkNotNull(redirectUri)))

    private suspend fun beginTransition(
        sessionId: String, expected: SessionState, grant: WalletIssuanceGrant? = null,
    ): ActiveSession? {
        val active = loadActive(sessionId) ?: return null
        val marked = mutex.withLock {
            if (sessions[sessionId] !== active || active.state != expected || (grant != null && active.resolved.grant != grant)) return@withLock false
            active.state = SessionState.PROCESSING
            true
        }
        if (!marked) return null
        try {
            refreshActiveKeys(active)
            persistActive(active)
        } catch (error: CancellationException) {
            invalidateActiveSessionBestEffort(sessionId)
            throw error
        } catch (error: Exception) {
            if (error !is IssuanceStageException) {
                log.error { "Could not claim issuance session (${error::class.simpleName})" }
            }
            invalidateActiveSessionBestEffort(sessionId)
            if (error is IssuanceStageException) throw error
            throw IssuanceStageException(WalletIssuanceErrorCode.STORAGE, error)
        }
        return active
    }

    private suspend fun refreshActiveKeys(active: ActiveSession) {
        if (active.request.key == null) {
            active.keyMaterial = resolvePersistedKeyMaterial(active.keyId, active.keyMaterial.exportPublicJwkObject().toString())
        }
        active.selections = active.selections?.map { selected ->
            selected.copy(bindings = selected.bindings.mapIndexed { index, binding ->
                val requested = selected.selection.holderBindings[index]
                if (requested.key != null || (requested.keyId == null && active.request.key != null)) binding
                else binding.copy(material = resolvePersistedKeyMaterial(
                    binding.material.keyId, binding.material.exportPublicJwkObject().toString()))
            })
        }
    }

    private class ActiveSessionReadException(cause: Exception) : Exception(cause)

    private suspend fun loadActive(sessionId: String): ActiveSession? {
        if (mutex.withLock { runtime.closed }) return null
        val cached = mutex.withLock { sessions[sessionId] }
        val store = sessionStore
        suspend fun readRecord() = try {
            store?.get(activeRecordId(sessionId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw ActiveSessionReadException(error)
        }
        val record = readRecord()
        if (cached != null && (!cached.persistable || store == null || record == cached.persistedSnapshot)) {
            mutex.withLock {
                if (sessions[sessionId] !== cached) return null
                // An in-flight operation keeps its claim even after the holder's decision window closes.
                if (cached.state == SessionState.PROCESSING || cached.expiresAtEpochMilliseconds > nowEpochMilliseconds()) return cached
                sessions.remove(sessionId)
            }
            withContext(NonCancellable) { removePersistedActiveBestEffort(cached) }
            return null
        }
        mutex.withLock { if (sessions[sessionId] === cached) sessions.remove(sessionId) }
        if (store == null || record == null) return null
        require(record.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION && record.sessionId == sessionId) {
            "Stored issuance session binding is invalid"
        }
        val persisted = json.decodeFromString<PersistedActiveSession>(record.payload)
        require(persisted.public.id == sessionId) { "Stored issuance session identifier is invalid" }
        if (persisted.state == SessionState.PROCESSING) {
            // Another runtime may still own the grant, or its remote response may have been lost.
            // Keep the marker: loading it must never release another runtime's claim.
            throw IssuanceStageException(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN)
        }
        if (persisted.expiresAtEpochMilliseconds <= nowEpochMilliseconds()) {
            mutex.withLock { removeUnchangedRecord(record) }
            return null
        }

        val offer = persisted.offer?.let { json.decodeFromString<CredentialOffer>(it) }
        // The store is an integrity-protected persistence boundary. Restore the resolution snapshot
        // established when the session started, then revalidate its protocol bindings below.
        val issuerMetadata = json.decodeFromString<ResolvedCredentialIssuerMetadata>(persisted.issuerMetadata)
        val authorizationServerMetadata =
            json.decodeFromString<AuthorizationServerMetadata>(persisted.authorizationServerMetadata)
        val offeredCredentials = if (offer != null) OfferedCredentialResolver.resolveOfferedCredentials(offer, issuerMetadata.metadata)
            else persisted.public.offer.credentials.map { OfferedCredentialResolver.ResolvedCredentialOffer(it.configurationId,
                issuerMetadata.metadata.credentialConfigurationsSupported.getValue(it.configurationId)) }
        val resolved = ResolvedOffer(offer, issuerMetadata, authorizationServerMetadata, offeredCredentials, persisted.public.offer.grant)
        validatePersistedResolution(persisted.public, resolved)

        val request = WalletIssuanceOfferRequest(
            offerJson = persisted.offer?.let { Json.parseToJsonElement(it).jsonObject },
            credentialIssuer = issuerMetadata.metadata.credentialIssuer.takeIf { offer == null },
            credentialConfigurationIds = offeredCredentials.map { it.credentialConfigurationId }.takeIf { offer == null },
            keyId = persisted.request.keyId,
            did = persisted.request.did,
            tokenRequestHeaders = persisted.request.tokenRequestHeaders,
        )
        val keyMaterial = resolvePersistedKeyMaterial(persisted.request.keyId, persisted.selectedPublicJwk)
        require((persisted.authorization != null) == (persisted.codeVerifier != null)) {
            "Stored issuance session PKCE binding is invalid"
        }
        when (persisted.state) {
            SessionState.AWAITING_ACCEPTANCE -> require(persisted.pendingProof == null && persisted.authorization == null) {
                "Stored review session already contains authorization state"
            }

            SessionState.AWAITING_SIGNATURE -> require(persisted.pendingProof != null && persisted.selections != null &&
                persisted.authorization == null && persisted.pendingProof.expiresAt == persisted.expiresAtEpochMilliseconds) {
                "Stored signing continuation is incomplete"
            }

            SessionState.AWAITING_CALLBACK -> require(persisted.pendingProof == null && persisted.authorization != null && persisted.selections != null) {
                "Stored callback session is missing authorization state"
            }

            SessionState.PROCESSING -> Unit
        }
        val authorization = persisted.authorization?.let { public ->
            require(!persisted.request.clientId.isNullOrBlank() && persisted.request.redirectUri == public.redirectUri) {
                "Stored browser registration does not match the authorization"
            }
            val codeVerifier = requireNotNull(persisted.codeVerifier)
            val method = requireNotNull(PKCEManager.CodeChallengeMethod.fromString(public.pkce.codeChallengeMethod)) {
                "Stored issuance session contains an unsupported PKCE method"
            }
            require(
                PKCEManager.generateCodeChallenge(codeVerifier, method) == public.pkce.codeChallenge
            ) { "Stored issuance session PKCE binding is invalid" }
            AuthorizationState(
                public = public,
                pkce = PKCEManager.PKCEData(
                    codeVerifier,
                    public.pkce.codeChallenge,
                    method,
                ),
            )
        }
        val active = ActiveSession(
            public = persisted.public,
            request = request,
            clientId = persisted.request.clientId,
            redirectUri = persisted.request.redirectUri,
            resolved = resolved,
            keyMaterial = keyMaterial,
            keyId = persisted.request.keyId,
            authorization = authorization,
            state = persisted.state,
            pendingProof = persisted.pendingProof,
            tokenRequestAnonymous = persisted.pendingProof?.anonymous ?: false,
            expiresAtEpochMilliseconds = persisted.expiresAtEpochMilliseconds,
            attestationChallenge = persisted.attestationChallenge,
            authorizationServerDpopNonce = persisted.authorizationServerDpopNonce,
            persistedSnapshot = record,
            reviewedSelections = persisted.reviewedSelections,
            selections = persisted.selections?.let { accepted ->
                val remaining = persisted.pendingProof?.remainingSelections(accepted, issuerMetadata.metadata) { it.selection } ?: accepted
                remaining.map { ResolvedWalletCredentialSelection(it.selection, restoreBindings(it.bindings)) }
            },
        )
        return mutex.withLock {
            if (runtime.closed) return@withLock null
            sessions[sessionId] ?: if (readRecord() == record) {
                active.also { sessions[sessionId] = it }
            } else null
        }
    }

    private fun validatePersistedResolution(
        public: WalletIssuanceSession,
        resolved: ResolvedOffer,
    ) {
        require(resolved.issuerMetadata.metadata.credentialIssuer == public.offer.issuer.identifier) {
            "Stored issuance session issuer binding is invalid"
        }
        require(resolved.offer == null || resolved.issuerMetadata.metadata.credentialIssuer == resolved.offer.credentialIssuer) {
            "Stored credential issuer metadata binding is invalid"
        }
        require(resolved.authorizationServerMetadata.issuer in resolved.issuerMetadata.metadata.authorizationServerIssuers()) {
            "Stored authorization server binding is invalid"
        }
        require(
            resolved.offeredCredentials.map { it.credentialConfigurationId } ==
                    public.offer.credentials.map { it.configurationId }
        ) { "Stored offered credential binding is invalid" }
        // The released record already stores the selected grant and its resolved server.
        val offered = resolved.offer?.getGrantTypes().orEmpty()
        val grant = resolved.grant
        val supported = if (grant == WalletIssuanceGrant.AUTHORIZATION_CODE) GrantType.AuthorizationCode else GrantType.PreAuthorizedCode
        require(if (offered.isEmpty()) grant == WalletIssuanceGrant.AUTHORIZATION_CODE else supported in offered) {
            "Stored issuance grant binding is invalid"
        }
        require(resolved.authorizationServerMetadata.issuer in grantServers(resolved.offer, grant, resolved.issuerMetadata.metadata)) {
            "Stored grant authorization server binding is invalid"
        }
    }

    private suspend fun resolvePersistedKeyMaterial(
        keyId: String?,
        selectedPublicJwk: String,
    ): WalletKeyStoreEntry {
        val keyMaterial = wallet.resolveKeyMaterial(keyId, setOf(KeyUsage.SIGN))
            ?: throw IssuanceStageException(WalletIssuanceErrorCode.CRYPTO)
        val expected = Json.parseToJsonElement(selectedPublicJwk).jsonObject
        if (!publicJwkMatches(keyMaterial.exportPublicJwkObject(), expected))
            throw IssuanceStageException(WalletIssuanceErrorCode.CRYPTO)
        return keyMaterial
    }

    private suspend fun persistActive(active: ActiveSession) {
        val store = sessionStore ?: return
        if (!active.persistable) {
            active.persistedSnapshot?.let { expected ->
                if (!runtime.compareAndSet(expected, null)) {
                    throw IssuanceStageException(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN)
                }
                active.persistedSnapshot = null
            }
            return
        }
        val payload = PersistedActiveSession(
            reviewedSelections = active.reviewedSelections,
            selections = active.selections?.map { selected ->
                val bindings = persistBindings(selected.bindings)
                val holders = bindings.map { CredentialHolderBinding(it.keyId, it.did) }
                PersistedCredentialSelection(selected.selection.copy(holderBindings = holders), bindings)
            },
            public = active.public,
            request = PersistedRequest(
                keyId = active.keyId,
                did = active.did,
                clientId = active.clientId,
                redirectUri = active.redirectUri,
                tokenRequestHeaders = active.request.tokenRequestHeaders,
            ),
            offer = active.resolved.offer?.let { json.encodeToString(it) },
            issuerMetadata = json.encodeToString(active.resolved.issuerMetadata),
            authorizationServerMetadata = json.encodeToString(active.resolved.authorizationServerMetadata),
            selectedPublicJwk = active.keyMaterial.exportPublicJwkObject().toString(),
            authorization = active.authorization?.public,
            codeVerifier = active.authorization?.pkce?.codeVerifier,
            state = active.state,
            pendingProof = active.pendingProof.takeIf { active.state == SessionState.AWAITING_SIGNATURE },
            expiresAtEpochMilliseconds = active.expiresAtEpochMilliseconds,
            attestationChallenge = active.attestationChallenge,
            authorizationServerDpopNonce = active.authorizationServerDpopNonce,
        )
        val expected = active.persistedSnapshot
        val replacement = WalletIssuanceSessionRecord(
            id = activeRecordId(active.public.id),
            sessionId = active.public.id,
            kind = WalletIssuanceSessionRecordKind.ACTIVE_SESSION,
            payload = json.encodeToString(payload),
            // Monotonic per-record updates also prevent identical state from creating an ABA race.
            updatedAtEpochMilliseconds = maxOf(Clock.System.now().toEpochMilliseconds(),
                expected?.updatedAtEpochMilliseconds?.plus(1) ?: Long.MIN_VALUE),
        )
        if (expected == null) store.put(replacement)
        else if (!runtime.compareAndSet(expected, replacement)) {
            throw IssuanceStageException(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN)
        }
        active.persistedSnapshot = replacement
    }

    private suspend fun removePersistedActive(active: ActiveSession) {
        val expected = active.persistedSnapshot
        if (expected == null || runtime.compareAndSet(expected, null)) {
            active.persistedSnapshot = null
            removeFlowFreshnessBestEffort(active.public.id)
        }
    }

    private suspend fun removeFlowFreshnessBestEffort(sessionId: String) {
        try {
            runtime.removeChallengeFlow(sessionId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            log.warn { "Could not clean up completed issuance freshness" }
        }
    }

    private suspend fun prunePersistedActiveSessions() {
        val store = sessionStore ?: return
        val records = store.list()
        val now = nowEpochMilliseconds()
        val expired = records.filter {
            it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION &&
                    runCatching { json.decodeFromString<PersistedActiveSession>(it.payload).let { active ->
                        active.state != SessionState.PROCESSING && active.expiresAtEpochMilliseconds <= now
                    } }
                        .getOrDefault(false)
        }
        expired.forEach { record ->
            mutex.withLock { removeUnchangedRecord(record) }
        }
        val stale = records
            .filterNot { expired.any { removed -> removed.id == it.id } }
            .filter { it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION &&
                json.decodeFromString<PersistedActiveSession>(it.payload).state != SessionState.PROCESSING }
            .sortedByDescending { it.updatedAtEpochMilliseconds }
            .drop(MAX_ACTIVE_SESSIONS)
        stale.forEach { record ->
            mutex.withLock { removeUnchangedRecord(record) }
        }
    }

    private suspend fun retainDeferred(record: DeferredRecord, preserveOnFailure: Boolean = true): Unit = mutex.withLock {
        check(!runtime.closed) { "Wallet issuance is closed" }
        // Keep accepted remote progress available even if durable storage temporarily fails.
        if (preserveOnFailure) deferred[record.public.id] = record
        val store = sessionStore?.takeIf { record.persistable } ?: run {
            deferred[record.public.id] = record
            return
        }
        try {
            val remote = record.content as? DeferredContent.Remote
            val material = record.keyMaterial ?: remote?.request?.keyMaterial
            val notificationEndpoint = record.notificationEndpoint ?: remote?.request?.notificationEndpoint
            // Received local-save records must not keep a credential-request token unless a later
            // issuer notification still needs it after process restart.
            val persistNotificationAuth = record.content is DeferredContent.Received &&
                !record.notificationId.isNullOrBlank() &&
                !notificationEndpoint.isNullOrBlank()
            val payload = PersistedDeferredRecord(
                content = when (val content = record.content) {
                    is DeferredContent.Received -> PersistedDeferredContent.Received(content.credentials)
                    is DeferredContent.Remote -> content.request.let { request ->
                        PersistedDeferredContent.Remote(PersistedDeferredRequest(
                            validation = request.validation,
                            bindings = persistBindings(request.bindings),
                            endpoint = request.endpoint,
                            transactionId = request.transactionId,
                            accessToken = request.accessToken,
                            tokenType = request.tokenType,
                            dpop = request.dpop,
                            dpopNonce = request.dpopNonce,
                            keyId = request.keyId,
                            selectedPublicJwk = request.selectedPublicJwk,
                            label = request.label,
                            metadata = request.metadata,
                            notificationEndpoint = request.notificationEndpoint,
                            nextPollAtEpochMilliseconds = request.nextPollAtEpochMilliseconds,
                            credentialIssuer = request.credentialIssuer,
                            issuerMetadataJson = request.issuerMetadataJson,
                        ))
                    }
                },
                claimed = record.claimed,
                // Presentation fields are derived from retained content, not a second persisted source of truth.
                public = record.public.copy(status = WalletIssuanceContinuationStatus.UNRESOLVED, displayMetadataJson = null),
                sessionId = record.sessionId,
                notificationEndpoint = notificationEndpoint,
                notificationId = record.notificationId,
                accessToken = if (persistNotificationAuth) {
                    record.accessToken ?: remote?.request?.accessToken
                } else null,
                tokenType = if (persistNotificationAuth) {
                    record.tokenType ?: remote?.request?.tokenType
                } else null,
                dpop = if (persistNotificationAuth) record.dpop ?: remote?.request?.dpop else null,
                keyId = if (persistNotificationAuth) material?.keyId ?: remote?.request?.keyId else null,
                selectedPublicJwk = if (persistNotificationAuth) {
                    material?.exportPublicJwkObject()?.toString() ?: remote?.request?.selectedPublicJwk
                } else null,
            )
            val replacement = WalletIssuanceSessionRecord(
                id = deferredRecordId(record.public.id),
                sessionId = record.sessionId,
                kind = WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL,
                payload = json.encodeToString(payload),
                updatedAtEpochMilliseconds = nowEpochMilliseconds(),
            )
            val expected = record.persistedSnapshot
            if (expected == null) store.put(replacement)
            else check(runtime.compareAndSet(expected, replacement)) { "Issuance continuation changed during the operation" }
            record.persistedSnapshot = replacement
            deferred[record.public.id] = record
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw IssuanceStageException(WalletIssuanceErrorCode.STORAGE, error)
        }
    }

    /** Retains a validated response before local writes; resumption never needs an issuer request. */
    internal suspend fun storeReceivedCredentials(
        credentials: List<StoredCredential>,
        configurationId: String?,
        credentialIdentifier: String?,
        persistable: Boolean,
        beforeCredentialsStored: suspend (Int) -> Unit,
        onCredentialStored: suspend (StoredCredential) -> Unit,
        sessionId: String? = null,
        notificationEndpoint: String? = null,
        notificationId: String? = null,
        accessToken: String? = null,
        tokenType: String? = null,
        dpop: Set<String>? = null,
        keyMaterial: WalletKeyStoreEntry? = null,
    ): WalletIssuanceOutcome {
        require(credentials.isNotEmpty())
        val public = WalletIssuanceContinuation(Uuid.random().toString(), configurationId, credentialIdentifier = credentialIdentifier)
        val record = DeferredRecord(
            content = DeferredContent.Received(credentials),
            public = public,
            sessionId = sessionId ?: public.id,
            persistable = persistable,
            notificationEndpoint = notificationEndpoint,
            notificationId = notificationId,
            accessToken = accessToken,
            tokenType = tokenType,
            dpop = dpop,
            keyMaterial = keyMaterial,
        )
        if (!mutex.withLock { !runtime.closed && pollingDeferred.add(public.id) }) return invalidSession(record.sessionId)
        try {
            try {
                withContext(NonCancellable) {
                    retainDeferred(record)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.error { "Could not checkpoint received credentials for issuance session (${error::class.simpleName})" }
                deliverCredentialNotification(
                    httpClient = httpClient,
                    target = record.notificationTarget(),
                    event = NotificationEvent.CREDENTIAL_FAILURE,
                )
                return failed(record.sessionId, WalletIssuanceErrorCode.STORAGE, deferredCredentials = listOf(public))
            }
            currentCoroutineContext().ensureActive()
            return resumeDeferredClaimed(public.id, beforeCredentialsStored, onCredentialStored)
        } finally {
            withContext(NonCancellable) { mutex.withLock { pollingDeferred.remove(public.id) } }
        }
    }

    /** Retains a validated Credential Endpoint continuation for either full-flow entry point. */
    internal suspend fun retainDeferredCredential(
        public: WalletIssuanceContinuation,
        configuration: CredentialConfiguration,
        selection: ResolvedWalletCredentialSelection,
        proofRequired: Boolean,
        endpoint: String,
        transactionId: String,
        accessToken: String,
        tokenType: String,
        dpopAlgorithms: Set<String>?,
        senderKey: WalletKeyStoreEntry,
        persistable: Boolean,
        label: String?,
        metadata: JsonObject?,
        sessionId: String = public.id,
        dpopNonce: String? = null,
        credentialIssuer: String? = null,
        /** Issuer metadata resolved for this issuance, including its encryption profile. */
        issuerMetadataSnapshot: CredentialIssuerMetadata? = null,
        notificationEndpoint: String? = null,
    ) {
        retainDeferred(DeferredRecord(
            public = public,
            sessionId = sessionId,
            persistable = persistable,
            notificationEndpoint = notificationEndpoint,
            accessToken = accessToken,
            tokenType = tokenType,
            dpop = dpopAlgorithms,
            keyMaterial = senderKey,
            content = DeferredContent.Remote(DeferredRequest(
                validation = DeferredResponseValidation.Configured(configuration, proofRequired),
                bindings = selection.bindings,
                endpoint = endpoint,
                transactionId = transactionId,
                accessToken = accessToken,
                tokenType = tokenType,
                dpop = dpopAlgorithms,
                dpopNonce = dpopNonce,
                keyMaterial = senderKey,
                keyId = senderKey.keyId,
                selectedPublicJwk = senderKey.exportPublicJwkObject().toString(),
                label = label,
                metadata = metadata,
                notificationEndpoint = notificationEndpoint,
                nextPollAtEpochMilliseconds = nextDeferredPoll(requireNotNull(public.intervalSeconds)),
                credentialIssuer = credentialIssuer,
                issuerMetadataJson = issuerMetadataSnapshot?.let { json.encodeToString(it) },
            )),
        ))
    }

    private suspend fun loadDeferred(id: String): DeferredRecord? {
        val cached = mutex.withLock { deferred[id] }
        if (cached != null && !cached.persistable) return cached
        val record = sessionStore?.get(deferredRecordId(id))
        if (cached != null && (sessionStore == null || record == cached.persistedSnapshot)) {
            return cached.copy(content = when (val content = cached.content) {
                is DeferredContent.Received -> content
                is DeferredContent.Remote -> content.request.let {
                    DeferredContent.Remote(it.copy(keyMaterial = resolvePersistedKeyMaterial(it.keyId, it.selectedPublicJwk),
                        bindings = restoreBindings(persistBindings(it.bindings))))
                }
            })
        }
        if (record == null) {
            mutex.withLock { deferred.remove(id) }
            return null
        }
        require(record.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL) {
            "Stored deferred credential binding is invalid"
        }
        val persisted = decodePersistedDeferred(record)
        require(persisted.public.id == id && persisted.sessionId == record.sessionId) {
            "Stored deferred credential binding is invalid"
        }
        val content = when (val content = persisted.content) {
            is PersistedDeferredContent.Received -> DeferredContent.Received(content.credentials)
            is PersistedDeferredContent.Remote -> content.request.let {
                val bindings = restoreBindings(it.bindings)
                require(bindings.isNotEmpty()) { "Stored deferred credential has no holder bindings" }
                val senderKey = resolvePersistedKeyMaterial(it.keyId, it.selectedPublicJwk)
                if (it.validation is DeferredResponseValidation.ReleasedSingleKey) {
                    require(bindings.size == 1 && publicJwkMatches(
                        bindings.single().material.exportPublicJwkObject(), senderKey.exportPublicJwkObject(),
                    )) { "Released continuation holder does not match its saved key" }
                }
                DeferredContent.Remote(DeferredRequest(
                    validation = it.validation, bindings = bindings,
                    endpoint = it.endpoint, transactionId = it.transactionId, accessToken = it.accessToken,
                    tokenType = it.tokenType, dpop = it.dpop, dpopNonce = it.dpopNonce,
                    keyMaterial = senderKey,
                    keyId = it.keyId, selectedPublicJwk = it.selectedPublicJwk, label = it.label, metadata = it.metadata,
                    notificationEndpoint = it.notificationEndpoint,
                    nextPollAtEpochMilliseconds = it.nextPollAtEpochMilliseconds,
                    credentialIssuer = it.credentialIssuer,
                    issuerMetadataJson = it.issuerMetadataJson,
                ))
            }
        }
        val restoredKey = persisted.keyId?.let { keyId ->
            resolvePersistedKeyMaterial(
                keyId,
                requireNotNull(persisted.selectedPublicJwk) { "Stored deferred credential is missing the holder public key" },
            )
        }
        return DeferredRecord(
            content = content,
            claimed = persisted.claimed,
            persistedSnapshot = record,
            public = persisted.public,
            sessionId = persisted.sessionId,
            persistable = true,
            notificationEndpoint = persisted.notificationEndpoint,
            notificationId = persisted.notificationId,
            accessToken = persisted.accessToken,
            tokenType = persisted.tokenType,
            dpop = persisted.dpop,
            keyMaterial = restoredKey,
        )
    }

    private suspend fun removeDeferred(record: DeferredRecord) {
        mutex.withLock {
            record.persistedSnapshot?.let {
                check(removeUnchangedRecord(it)) { "Issuance continuation changed before completion" }
            }
            deferred.remove(record.public.id)
        }
    }

    /** Called under the runtime mutex; atomic stores also exclude other service processes. */
    private suspend fun removeUnchangedRecord(record: WalletIssuanceSessionRecord): Boolean {
        if (!runtime.compareAndSet(record, null)) return false
        when (record.kind) {
            WalletIssuanceSessionRecordKind.CLIENT_ATTESTATION_FRESHNESS -> Unit
            WalletIssuanceSessionRecordKind.ACTIVE_SESSION -> {
                sessions.remove(record.sessionId)
                removeFlowFreshnessBestEffort(record.sessionId)
            }
            WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL ->
                deferred.entries.removeAll { deferredRecordId(it.key) == record.id }
        }
        return true
    }

    private suspend fun removeSession(sessionId: String) {
        val active = mutex.withLock { sessions.remove(sessionId) }
        active?.let { removePersistedActive(it) }
    }

    private suspend fun invalidateActiveSessionBestEffort(sessionId: String, expected: ActiveSession? = null) {
        withContext(NonCancellable) {
            val active = mutex.withLock {
                if (expected == null || sessions[sessionId] === expected) sessions.remove(sessionId) else null
            }
            active?.let { removePersistedActiveBestEffort(it) }
        }
    }

    private suspend fun removePersistedActiveBestEffort(active: ActiveSession) {
        try {
            removePersistedActive(active)
        } catch (_: Exception) {
            // A retained PROCESSING marker reports uncertainty when next loaded.
        }
    }

    private suspend fun restoreOffer(
        active: ActiveSession,
        from: Set<SessionState> = setOf(SessionState.PROCESSING),
    ): Boolean = mutex.withLock {
        if (sessions[active.public.id] !== active || active.state !in from) return@withLock false
        val restored = active.copy(
            state = SessionState.AWAITING_ACCEPTANCE,
            authorization = null,
            expiresAtEpochMilliseconds = nowEpochMilliseconds() + sessionPolicy.reviewTtl.inWholeMilliseconds,
        )
        persistActive(restored)
        sessions[active.public.id] = restored
        true
    }

    private suspend fun restoreOfferAfterFailure(
        active: ActiveSession, code: WalletIssuanceErrorCode, message: String? = null,
    ): WalletIssuanceOutcome.Failed {
        val canRetry = try {
            restoreOffer(active)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return failAndRemove(active, (error as? IssuanceStageException)?.code ?: WalletIssuanceErrorCode.STORAGE)
        }
        return failed(active.public.id, code, retry = IssuanceRetry.OFFER.takeIf { canRetry }, message = message)
    }

    private suspend fun rollbackAuthorizationStart(active: ActiveSession) = withContext<Unit>(NonCancellable) {
        try {
            restoreOffer(active, setOf(SessionState.PROCESSING, SessionState.AWAITING_CALLBACK))
        } catch (_: Exception) {
            invalidateActiveSessionBestEffort(active.public.id, expected = active)
        }
    }

    private suspend fun failAndRemove(
        active: ActiveSession,
        code: WalletIssuanceErrorCode,
        storedIds: List<String> = emptyList(),
        deferredCredentials: List<WalletIssuanceContinuation> = emptyList(),
        failure: CredentialIssuanceFailure? = null,
        receiptFailure: CredentialReceiptTrustException? = null,
    ): WalletIssuanceOutcome.Failed {
        invalidateActiveSessionBestEffort(active.public.id, expected = active)
        return failed(active.public.id, code, storedIds, deferredCredentials, failure, receiptFailure = receiptFailure)
    }

    private enum class IssuanceRetry { OFFER, SIGNING }

    private suspend fun failed(
        sessionId: String,
        code: WalletIssuanceErrorCode,
        storedIds: List<String> = emptyList(),
        deferredCredentials: List<WalletIssuanceContinuation> = emptyList(),
        failure: CredentialIssuanceFailure? = null,
        canRetryOffer: Boolean = false,
        receiptFailure: CredentialReceiptTrustException? = null,
    ): WalletIssuanceOutcome.Failed {
        emitEvent(WalletSessionEvent.issuance_failed)
        return WalletIssuanceOutcome.Failed(
            sessionId = sessionId,
            error = WalletIssuanceError(
                code = code,
                message = receiptFailure?.message ?: code.publicDescription(),
                canRetryOffer = canRetryOffer,
                issuerTrustFailed = receiptFailure != null,
            ),
            storedCredentialIds = storedIds.toList(),
            deferredCredentials = deferredCredentials.toList(),
            failure = failure,
            signingApprovalRequired = retry == IssuanceRetry.SIGNING,
        )
    }

    private suspend fun emitEvent(event: WalletSessionEvent) {
        try {
            onEvent(event)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Observers are isolated from protocol state transitions.
        }
    }

    private fun invalidSession(sessionId: String): WalletIssuanceOutcome.Failed =
        WalletIssuanceOutcome.Failed(
            sessionId = sessionId,
            error = WalletIssuanceError(
                WalletIssuanceErrorCode.INVALID_SESSION,
                WalletIssuanceErrorCode.INVALID_SESSION.publicDescription(),
            ),
        )

    private fun WalletIssuanceErrorCode.publicDescription(): String = when (this) {
        WalletIssuanceErrorCode.INVALID_SESSION -> "The issuance session is unknown, expired, or already consumed."
        WalletIssuanceErrorCode.INVALID_CALLBACK -> "The authorization callback did not match the issuance session."
        WalletIssuanceErrorCode.INVALID_INPUT -> "The issuance continuation input is incomplete or invalid."
        WalletIssuanceErrorCode.AUTHORIZATION_FAILED -> "The authorization server rejected the authorization request."
        WalletIssuanceErrorCode.ISSUER_METADATA -> "The issuer metadata is incomplete or inconsistent."
        WalletIssuanceErrorCode.ISSUER_RESPONSE -> "The issuer returned an invalid or unsuccessful response."
        WalletIssuanceErrorCode.NETWORK -> "The issuer could not be reached."
        WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN -> "A deferred request is still in progress or its response was lost. The wallet will not automatically repeat it."
        WalletIssuanceErrorCode.STORAGE_OUTCOME_UNCERTAIN -> "Saving this credential batch is still in progress or was interrupted. Another writer cannot safely take over automatically."
        WalletIssuanceErrorCode.CRYPTO -> "The selected holder key could not create the required proof."
        WalletIssuanceErrorCode.STORAGE -> "The issued credential could not be stored."
        WalletIssuanceErrorCode.PROTOCOL -> "The issuance response did not satisfy OpenID4VCI 1.0 requirements."
        WalletIssuanceErrorCode.ISSUER_NOT_TRUSTED -> "The credential issuer is not trusted. No credentials from this issuer response were stored."
        WalletIssuanceErrorCode.ISSUER_TRUST_UNAVAILABLE -> "The trust of the credential issuer could not be established. No credentials from this issuer response were stored."
    }

    private fun IssuerNotTrustedException.errorCode(): WalletIssuanceErrorCode =
        if (trustSourceUnavailable) WalletIssuanceErrorCode.ISSUER_TRUST_UNAVAILABLE else WalletIssuanceErrorCode.ISSUER_NOT_TRUSTED

    private fun nextDeferredPoll(intervalSeconds: Long, current: Long = nowEpochMilliseconds()): Long {
        val delay = intervalSeconds.seconds.inWholeMilliseconds
        return if (current > Long.MAX_VALUE - delay) Long.MAX_VALUE else current + delay
    }

    private fun nowEpochMilliseconds(): Long = now().toEpochMilliseconds()

    internal data class ResolvedOffer(
        val offer: CredentialOffer?,
        val issuerMetadata: ResolvedCredentialIssuerMetadata,
        val authorizationServerMetadata: AuthorizationServerMetadata,
        val offeredCredentials: List<OfferedCredentialResolver.ResolvedCredentialOffer>,
        val grant: WalletIssuanceGrant,
        val discoveryHeaders: io.ktor.http.Headers = io.ktor.http.Headers.Empty,
    )

    internal data class AuthorizationState(
        val public: WalletIssuanceAuthorization,
        val pkce: PKCEManager.PKCEData,
    )

    internal data class ActiveSession(
        val public: WalletIssuanceSession,
        val request: WalletIssuanceOfferRequest,
        var clientId: String?,
        var redirectUri: String?,
        val resolved: ResolvedOffer,
        var keyMaterial: WalletKeyStoreEntry,
        val keyId: String?,
        var authorization: AuthorizationState?,
        var state: SessionState,
        var expiresAtEpochMilliseconds: Long,
        var attestationChallenge: String? = null,
        var authorizationServerDpopNonce: String? = null,
        var challengeContext: ClientAttestationChallengeContext? = null,
        /**
         * Whether the token request for this session used anonymous pre-authorized access.
         * Restored with a pending proof so a retry keeps the original proof issuer binding.
         */
        var tokenRequestAnonymous: Boolean = false,
        var pendingProof: PendingIssuanceProof? = null,
        var persistedSnapshot: WalletIssuanceSessionRecord? = null,
        var reviewedSelections: List<ReviewedCredentialSelection>? = null,
        var selections: List<ResolvedWalletCredentialSelection>? = null,
    ) {
        val persistable: Boolean get() = keyMaterial.keyReference != null
    }

    internal sealed interface DeferredContent {
        data class Remote(val request: DeferredRequest) : DeferredContent
        data class Received(val credentials: List<StoredCredential>) : DeferredContent {
            init { require(credentials.isNotEmpty()) }
        }
    }

    internal data class DeferredRecord(
        val content: DeferredContent,
        /** A remote claim cannot be replayed; a received claim cannot be stolen by another writer. */
        val claimed: Boolean = false,
        var persistedSnapshot: WalletIssuanceSessionRecord? = null,
        val public: WalletIssuanceContinuation,
        val sessionId: String,
        val persistable: Boolean,
        val notificationEndpoint: String? = null,
        val notificationId: String? = null,
        val accessToken: String? = null,
        val tokenType: String? = null,
        val dpop: Set<String>? = null,
        val keyMaterial: WalletKeyStoreEntry? = null,
    ) {
        init {
            require(content !is DeferredContent.Remote || public.credentialConfigurationId != null) {
                "A remote deferred credential must identify its requested configuration"
            }
        }
    }

    internal data class DeferredRequest(
        val validation: DeferredResponseValidation,
        val nextPollAtEpochMilliseconds: Long,
        val bindings: List<ResolvedCredentialHolderBinding>,
        val endpoint: String,
        val transactionId: String,
        val accessToken: String,
        val tokenType: String,
        val dpop: Set<String>?,
        val dpopNonce: String?,
        val keyMaterial: WalletKeyStoreEntry,
        val keyId: String?,
        val selectedPublicJwk: String,
        val label: String?,
        val metadata: JsonObject? = null,
        val credentialIssuer: String? = null,
        val issuerMetadataJson: String? = null,
        val notificationEndpoint: String? = null,
    )

    private data class ProtectedResponse(
        val response: HttpResponse,
        val dpopNonce: String?,
        val oauthError: String?,
    )

    @Serializable
    private data class PersistedRequest(
        val keyId: String?,
        val did: String?,
        val clientId: String? = null,
        val redirectUri: String? = null,
        val tokenRequestHeaders: Map<String, String>,
    )

    @Serializable
    private data class PersistedActiveSession(
        val reviewedSelections: List<ReviewedCredentialSelection>? = null,
        val selections: List<PersistedCredentialSelection>? = null,
        val public: WalletIssuanceSession,
        val request: PersistedRequest,
        val offer: String? = null,
        val issuerMetadata: String,
        val authorizationServerMetadata: String,
        val selectedPublicJwk: String,
        val authorization: WalletIssuanceAuthorization? = null,
        val codeVerifier: String? = null,
        val state: SessionState,
        val expiresAtEpochMilliseconds: Long,
        val attestationChallenge: String? = null,
        val authorizationServerDpopNonce: String? = null,
        val pendingProof: PendingIssuanceProof? = null,
    )

    @Serializable
    internal class PendingIssuanceProof(
        val token: TokenRequestBuilder.TokenResponse,
        val anonymous: Boolean,
        val expiresAt: Long,
        val target: CredentialIssuanceTarget,
        val storedIds: List<String>,
        val deferredIds: List<String>,
    )

    @Serializable
    internal sealed interface DeferredResponseValidation {
        @Serializable
        @kotlinx.serialization.SerialName("configured")
        data class Configured(val configuration: CredentialConfiguration, val proofRequired: Boolean) : DeferredResponseValidation

        /** Only for upgrading 1.1.0 records, which did not persist the original issuer configuration. */
        @Serializable
        @kotlinx.serialization.SerialName("released-single-key")
        data object ReleasedSingleKey : DeferredResponseValidation
    }

    /** Exact flat shape published in 1.1.0; confined to the persistence decoder. */
    @Serializable
    private data class ReleasedDeferredRecord(
        val public: WalletDeferredCredential,
        val sessionId: String,
        val endpoint: String,
        val transactionId: String,
        val accessToken: String,
        val tokenType: String,
        val dpop: Set<String>?,
        val dpopNonce: String?,
        val keyId: String?,
        val selectedPublicJwk: String,
        val label: String?,
        val metadata: JsonObject? = null,
    )

    private fun decodePersistedDeferred(record: WalletIssuanceSessionRecord): PersistedDeferredRecord {
        val payload = json.parseToJsonElement(record.payload).jsonObject
        if ("content" in payload) return json.decodeFromJsonElement<PersistedDeferredRecord>(payload)
        require("claimed" !in payload) { "A claimed continuation must contain its current-format content" }
        val released = json.decodeFromJsonElement<ReleasedDeferredRecord>(payload)
        val interval = released.public.intervalSeconds ?: 0
        require(interval >= 0) { "Stored deferred credential interval is invalid" }
        return PersistedDeferredRecord(
            public = WalletIssuanceContinuation(released.public),
            sessionId = released.sessionId,
            content = PersistedDeferredContent.Remote(PersistedDeferredRequest(
                validation = DeferredResponseValidation.ReleasedSingleKey,
                bindings = listOf(PersistedHolderBinding(released.keyId, null, released.selectedPublicJwk)),
                nextPollAtEpochMilliseconds = nextDeferredPoll(interval, record.updatedAtEpochMilliseconds),
                endpoint = released.endpoint, transactionId = released.transactionId,
                accessToken = released.accessToken, tokenType = released.tokenType,
                dpop = released.dpop, dpopNonce = released.dpopNonce,
                keyId = released.keyId, selectedPublicJwk = released.selectedPublicJwk,
                label = released.label, metadata = released.metadata,
            )),
        )
    }

    @Serializable
    private data class PersistedDeferredRecord(
        val content: PersistedDeferredContent,
        val claimed: Boolean = false,
        val public: WalletIssuanceContinuation,
        val sessionId: String,
        val notificationEndpoint: String? = null,
        val notificationId: String? = null,
        val accessToken: String? = null,
        val tokenType: String? = null,
        val dpop: Set<String>? = null,
        val keyId: String? = null,
        val selectedPublicJwk: String? = null,
    ) {
        init {
            require(content !is PersistedDeferredContent.Remote || public.credentialConfigurationId != null) {
                "A remote deferred credential must identify its requested configuration"
            }
        }
    }

    @Serializable
    private sealed interface PersistedDeferredContent {
        @Serializable
        @kotlinx.serialization.SerialName("remote")
        data class Remote(val request: PersistedDeferredRequest) : PersistedDeferredContent

        @Serializable
        @kotlinx.serialization.SerialName("received")
        data class Received(val credentials: List<StoredCredential>) : PersistedDeferredContent {
            init { require(credentials.isNotEmpty()) }
        }
    }

    @Serializable
    private data class PersistedDeferredRequest(
        val validation: DeferredResponseValidation,
        val nextPollAtEpochMilliseconds: Long,
        val bindings: List<PersistedHolderBinding>,
        val endpoint: String,
        val transactionId: String,
        val accessToken: String,
        val tokenType: String,
        val dpop: Set<String>?,
        val dpopNonce: String?,
        val keyId: String?,
        val selectedPublicJwk: String,
        val label: String?,
        val metadata: JsonObject? = null,
        val credentialIssuer: String? = null,
        val issuerMetadataJson: String? = null,
        val notificationEndpoint: String? = null,
    )

    private suspend fun resolveIssuanceKeyMaterial(
        inlineKey: DirectSerializedKey?,
        keyId: String?,
    ): WalletKeyStoreEntry =
        inlineKey?.key?.let { WalletKeyStoreEntry(it.getKeyId(), it, null) }
            ?: wallet.resolveKeyMaterial(keyId, setOf(KeyUsage.SIGN))
            ?: throw WalletSigningKeyUnavailableException("No holder key is available for credential issuance")

    private suspend fun WalletKeyStoreEntry.exportPublicJwkObject(): JsonObject {
        crypto2Key?.let { key ->
            val exported = requireNotNull(key.capabilities.publicKeyExporter) {
                "Key '$keyId' does not export public material"
            }.exportPublicKey().toPublicJwk(key.spec)
            return Json.parseToJsonElement(exported.data.toByteArray().decodeToString()).jsonObject
        }
        val legacy = requireNotNull(legacyKey) { "Key '$keyId' has no usable public representation" }
        return legacy.getPublicKey().exportJWKObject()
    }


    private class IssuanceStageException(
        val code: WalletIssuanceErrorCode,
        cause: Throwable? = null,
        val failure: CredentialIssuanceFailure? = null,
        val receiptFailure: CredentialReceiptTrustException? = null,
    ) : Exception(code.name, cause)

    @Serializable
    internal enum class SessionState { AWAITING_ACCEPTANCE, AWAITING_CALLBACK, PROCESSING, AWAITING_SIGNATURE }

    private companion object {
        const val MAX_ACTIVE_SESSIONS = 32
        const val ACTIVE_RECORD_PREFIX = "active:"
        const val DEFERRED_RECORD_PREFIX = "deferred:"

        fun activeRecordId(sessionId: String): String = "$ACTIVE_RECORD_PREFIX$sessionId"
        fun deferredRecordId(id: String): String = "$DEFERRED_RECORD_PREFIX$id"
    }
}
