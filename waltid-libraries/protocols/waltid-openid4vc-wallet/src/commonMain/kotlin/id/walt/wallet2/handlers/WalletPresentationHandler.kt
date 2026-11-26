@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.wallet2.handlers

import id.walt.errors.ClientFacingError
import id.walt.errors.HttpStatusError
import id.walt.errors.ClientStateConflictException
import id.walt.errors.ClientRequestException
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.credentials.signatures.sdjwt.locatedDisclosures
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.wallet2.status.WalletCredentialStatusSnapshot
import id.walt.wallet2.status.reviewGuard
import kotlinx.coroutines.withContext
import id.waltid.openid4vp.wallet.presentation.PresentationReviewGuard
import id.waltid.openid4vp.wallet.presentation.SelfIssuedIdTokenBuilder
import id.walt.wallet2.consent.*

import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.waltid.openid4vp.wallet.presentation.ScaPresentationAuthorizer
import kotlinx.coroutines.CancellationException
import id.waltid.openid4vp.wallet.PresentationKeys
import id.waltid.openid4vp.wallet.WalletPresentationIntegrationApi
import kotlin.time.TimeSource
import id.waltid.openid4vp.wallet.CredentialPresentationKey
import id.waltid.openid4vp.wallet.CredentialPresentationKeyResolver

import id.walt.credentials.formats.DigitalCredential
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.dcql.DcqlDisclosure
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.DcqlMatchingContext
import id.walt.sdjwt.metadata.type.ResolvedTypeMetadata
import id.walt.dcql.RequiredCredentialUnavailableException
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.holderpolicies.HolderPolicy
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier.openid.transactiondata.DecodedTransactionData
import id.walt.verifier.openid.transactiondata.decodeList
import id.walt.verifier.openid.transactiondata.validateRequestTransactionData
import id.walt.wallet2.data.HolderDidPolicy
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.HolderKeyBindingException
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.publicKeyThumbprint
import id.walt.credentials.formats.SdJwtCredential
import id.walt.wallet2.data.WalletKeyStoreEntry
import id.walt.wallet2.data.WalletSessionEvent
import id.walt.wallet2.data.resolveKeyMaterial
import id.walt.wallet2.data.resolveHolderKey
import id.walt.wallet2.handlers.WalletPresentationHandler.matchCredentials
import id.walt.wallet2.handlers.WalletPresentationHandler.matchCredentialsFromStore
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import id.waltid.openid4vp.wallet.PresentationRequestError
import id.waltid.openid4vp.wallet.PresentationRequestValidationResult
import id.waltid.openid4vp.wallet.PresentationRequestValidator
import id.waltid.openid4vp.wallet.PresentationValidationTransport
import id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.waltid.openid4vp.wallet.WalletPresentationFormatRegistry
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.ResolvedDcApiRequest
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.http.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.jvm.JvmInline
import kotlinx.coroutines.currentCoroutineContext

private val log = KotlinLogging.logger {}

// ---------------------------------------------------------------------------
// Shared VP request-source contract
// ---------------------------------------------------------------------------

/**
 * Common contract for request types that carry an untrusted OpenID4VP request URL.
 * Resolution and Request Object authentication always happen inside the wallet.
 */
interface VpRequestSource {
    val requestUrl: Url
}

// ---------------------------------------------------------------------------
// Request / response types
// ---------------------------------------------------------------------------

/**
 * Input for the full presentation flow.
 *
 * The request is resolved and authenticated by the wallet before credentials are selected.
 */
@Serializable
data class PresentCredentialRequest(
    /**
     * The OpenID4VP authorization request as a URL.
     * May be an openid4vp:// URL with inline parameters, or an https:// URL
     * whose request_uri parameter points to the actual request object.
     */
    override val requestUrl: Url,

    /** Inline signing key; takes precedence over [keyId]. */
    val key: DirectSerializedKey? = null,
    val keyId: String? = null,
    val did: String? = null,
    val runPolicies: Boolean? = null
) : VpRequestSource

internal fun WalletPresentResult.presentationOutcomeEvent(): WalletSessionEvent = when {
    transmissionSuccess == true -> WalletSessionEvent.presentation_completed
    transmissionSuccess == false -> WalletSessionEvent.presentation_failed
    getUrl != null || formPostHtml != null -> WalletSessionEvent.presentation_response_prepared
    else -> WalletSessionEvent.presentation_failed
}

private suspend fun Result<WalletPresentResult>.emitPresentationOutcome(
    onEvent: suspend (WalletSessionEvent) -> Unit,
): WalletPresentResult {
    exceptionOrNull()?.let { error ->
        onEvent(WalletSessionEvent.presentation_failed)
        throw error
    }
    return getOrThrow().also { result -> onEvent(result.presentationOutcomeEvent()) }
}

@Serializable
data class PresentCredentialIsolatedRequest(
    override val requestUrl: Url,
    val credentials: List<StoredCredential>,
    /** Inline signing key; takes precedence over [keyId]. */
    val key: DirectSerializedKey? = null,
    val keyId: String? = null,
    val did: String? = null
) : VpRequestSource

// Isolated step types

@Serializable
data class ResolveVpRequestRequest(
    override val requestUrl: Url,
) : VpRequestSource

@Serializable
data class ResolveVpRequestResult(
    /** Complete authenticated request to use for subsequent manual presentation steps. */
    val authorizationRequest: AuthorizationRequest,
    val nonce: String?,
    val clientId: String?,
    val responseUri: Url?,
    val hasRequestUri: Boolean,
    /** The DCQL query from the authorization request, ready to pass to match-credentials or present. */
    val dcqlQuery: DcqlQuery?,
)

@Serializable
data class MatchCredentialsRequest(
    val dcqlQuery: DcqlQuery,
    val credentials: List<StoredCredential>
)

/**
 * Request for matching a DCQL query against the wallet's own credential stores.
 * No credentials need to be supplied inline — they are loaded from the wallet.
 */
@Serializable
data class MatchCredentialsFromStoreRequest(
    val dcqlQuery: DcqlQuery
)

@Serializable
data class MatchCredentialsResult(
    /** DCQL query IDs for which at least one credential matched. */
    val matchedQueryIds: List<String>,
    /** Total number of credential matches across all query IDs. */
    val matchCount: Int,
    /** For each matched query ID, the wallet-assigned IDs of matching credentials. */
    val matchedCredentialIds: Map<String, List<String>>
)

/**
 * Request for a consent preview of an OpenID4VP authorization request.
 *
 * [key] (inline) takes precedence over [keyId] for wallet capability advertisement and format
 * validation during preview. Defaults to the wallet's default signing key.
 */
@Serializable
data class PreviewPresentationRequest(
    val requestUrl: Url,
    /** Inline signing key; takes precedence over [keyId]. */
    val key: DirectSerializedKey? = null,
    val keyId: String? = null,
)

/** Opaque identifier binding a presentation action to one reviewed request resolution. */
@Serializable
@JvmInline
value class PresentationPreviewHandle(val value: String) {
    init {
        require(value.isNotBlank()) { "Presentation preview handle must not be blank" }
    }

    override fun toString(): String = "PresentationPreviewHandle(<redacted>)"
}

sealed interface PreviewPresentationResult {
    val handle: PresentationPreviewHandle
    val resolvedAuthorizationRequest: ResolvedAuthorizationRequest
    val authorizationRequest: AuthorizationRequest
        get() = resolvedAuthorizationRequest.authorizationRequest

    data class Ready(
        override val handle: PresentationPreviewHandle,
        override val resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
        /** Response-encryption selection derived from this authenticated request, or `null` for a plain response. */
        val responseEncryption: ResponseEncryption.Metadata?,
        val credentialOptions: List<PresentationCredentialOption>,
        val credentialRequirements: List<PresentationCredentialRequirement>,
        val transactionData: List<PresentationTransactionDataItem>,
    ) : PreviewPresentationResult

    data class Invalid(
        override val handle: PresentationPreviewHandle,
        override val resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
        val error: PresentationRequestError,
    ) : PreviewPresentationResult
}

/**
 * Stateless consent-preview result for HTTP APIs that must not retain a server-side preview session.
 *
 * Same UI payload as [PreviewPresentationResult], but without a [PresentationPreviewHandle].
 * [authorizationRequest] is returned for display / technical details only — callers must **not**
 * echo it into [buildVpToken] or [sendAuthorizationResponse]. Complete the flow by passing the
 * original `requestUrl` to those steps (or [rejectPresentationByRequestUrl]).
 */
sealed interface StatelessPreviewPresentationResult {
    val authorizationRequest: AuthorizationRequest

    data class Ready(
        override val authorizationRequest: AuthorizationRequest,
        val keyId: String,
        val responseEncryption: ResponseEncryption.Metadata?,
        val credentialOptions: List<PresentationCredentialOption>,
        val credentialRequirements: List<PresentationCredentialRequirement>,
        val transactionData: List<PresentationTransactionDataItem>,
    ) : StatelessPreviewPresentationResult

    data class Invalid(
        override val authorizationRequest: AuthorizationRequest,
        val error: PresentationRequestError,
    ) : StatelessPreviewPresentationResult
}

data class PreviewDcApiPresentationRequest(
    val protocol: String,
    val data: JsonObject,
    val origin: String,
    val eligibleCredentialIds: Set<String>? = null,
)

data class PreviewDcApiPresentationResult(
    val requestId: String,
    val resolvedRequest: ResolvedDcApiRequest,
    val credentialOptions: List<PresentationCredentialOption>,
    val credentialRequirements: List<PresentationCredentialRequirement>,
    val transactionData: List<PresentationTransactionDataItem>,
)

data class PresentationCredentialRequirement(
    val options: List<List<String>>,
)

data class PresentationCredentialOption(
    val queryId: String,
    val credentialId: String,
    val multiple: Boolean,
    val format: String,
    val issuer: String?,
    val subject: String?,
    val label: String?,
    val credentialData: JsonObject,
    val disclosures: List<PresentationDisclosure>,
    val metadata: JsonObject? = null,
)

data class PresentationDisclosure(
    val path: String,
    val name: String?,
    val value: JsonElement,
    val selectivelyDisclosable: Boolean,
    /**
     * True when the value is presented whatever the user selects: the query requires it, or the
     * disclosures it needs are already presented for a required claim.
     */
    val required: Boolean,
    val selectable: Boolean,
    /** False for unrequested clear-text data that the credential must also transmit. */
    val requested: Boolean = true,
)

data class PresentationTransactionDataItem(
    val type: String,
    val credentialQueryIds: List<String>,
    val rawJson: JsonObject,
    val details: JsonObject,
)

@Serializable
data class PresentationCredentialSelection(
    val queryId: String,
    val credentialId: String,
)

@Serializable
data class PresentationDisclosureSelection(
    val queryId: String,
    val credentialId: String,
    val path: String,
)

@Serializable
data class SubmitPresentationRequest(
    val previewHandle: PresentationPreviewHandle,
    val selectedCredentialOptions: List<PresentationCredentialSelection>,
    val selectedDisclosureOptions: List<PresentationDisclosureSelection>? = null,
    val keyId: String? = null,
    val did: String? = null,
    val runPolicies: Boolean? = null,
    val paymentConsentRevision: String? = null,
)

@Serializable
data class RejectPresentationRequest(
    val previewHandle: PresentationPreviewHandle,
    val errorCode: String? = null,
    val errorDescription: String? = null,
)

/** Reject a presentation by re-resolving the original request URL (no preview handle / session). */
@Serializable
data class RejectPresentationByRequestUrlRequest(
    val requestUrl: Url,
    val errorCode: String? = null,
    val errorDescription: String? = null,
)

data class SubmitDcApiPresentationRequest(
    val requestId: String,
    val selectedCredentialOptions: List<PresentationCredentialSelection>,
    val selectedDisclosureOptions: List<PresentationDisclosureSelection>? = null,
    val did: String? = null,
    val paymentConsentRevision: String? = null,
)

class MissingPresentationPreviewException :
    IllegalStateException("Presentation request preview expired or was not found; preview the request again before responding."),
    HttpStatusError, ClientFacingError {
    override val status: Int get() = 404
}

/** The request's transaction data is invalid: the caller's request, so a 400 that keeps its message. */
class InvalidPresentationTransactionDataException(val reason: String) :
    ClientRequestException("Presentation request is invalid (invalid_transaction_data): $reason")

// ---------------------------------------------------------------------------
// Handler
// ---------------------------------------------------------------------------

/**
 * OpenID4VP 1.0 credential presentation logic.
 *
 * Delegates to [WalletPresentFunctionality2] from waltid-openid4vp-wallet,
 * exactly as the Enterprise wallet does. The wallet-specific work here is:
 * - resolving the holder key and DID from the [Wallet]
 * - providing the selectCredentialsForQuery lambda that streams from [Wallet.credentialStores]
 * - providing holder policies (currently none; extendable)
 *
 * Works exclusively with DCQL (OpenID4VP 1.0). Presentation Exchange is not
 * supported here by design.
 */
@OptIn(WalletPresentationIntegrationApi::class)
object WalletPresentationHandler {
    internal sealed interface PreviewedPresentation {
        val owner: Wallet?
        val requestUrl: Url
        val resolvedAuthorizationRequest: ResolvedAuthorizationRequest

        data class Ready(
            override val requestUrl: Url,
            override val resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
            /**
             * The concrete signing key selected while previewing. Submission re-resolves exactly this
             * key so that the request was validated against the key that actually signs the response.
             */
            val keyId: String,
            override val owner: Wallet? = null,
        ) : PreviewedPresentation {
            internal var review: RetainedPresentationReview? = null
            internal val paymentConsent = RetainedPaymentConsent()
        }

        data class Invalid(
            override val requestUrl: Url,
            override val resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
            val error: PresentationRequestError,
            override val owner: Wallet? = null,
        ) : PreviewedPresentation
    }

    private val previewedAuthorizationRequests =
        PreviewSessionStore<PreviewedPresentation>(sessionName = "Presentation")
    private val previewedDcApiRequests =
        PreviewSessionStore<PreviewedDcApiRequest>(sessionName = "Digital Credentials presentation")

    private data class PreviewedDcApiRequest(
        val owner: Wallet,
        val request: ResolvedDcApiRequest,
        val allowedCredentialIds: Set<String>,
    ) {
        val paymentConsent = RetainedPaymentConsent()
    }

    /**
     * Full presentation flow: resolve VP request → DCQL-match credentials
     * from wallet stores → sign → submit to verifier's response_uri.
     */
    suspend fun presentCredential(
        wallet: Wallet,
        request: PresentCredentialRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
    ): WalletPresentResult = presentCredential(
        wallet, request, onEvent, TransactionDataTypeRegistry(), beforeCredentialsUsed = {},
    )

    suspend fun presentCredential(
        wallet: Wallet,
        request: PresentCredentialRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        beforeCredentialsUsed: suspend (Int) -> Unit,
    ): WalletPresentResult = presentCredential(
        wallet, request, onEvent, TransactionDataTypeRegistry(), beforeCredentialsUsed,
    )

    suspend fun presentCredential(
        wallet: Wallet,
        request: PresentCredentialRequest,
        // Defaulted so a caller that only cares about transaction data need not opt into session
        // notifications, matching every other overload here.
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
    ): WalletPresentResult = presentCredentialWithTrust(
        wallet,
        request,
        onEvent,
        transactionDataTypeRegistry,
        ClientIdTrustConfiguration(),
    )

    suspend fun presentCredential(
        wallet: Wallet,
        request: PresentCredentialRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        beforeCredentialsUsed: suspend (Int) -> Unit,
    ): WalletPresentResult = presentCredentialWithTrust(
        wallet,
        request,
        onEvent,
        transactionDataTypeRegistry,
        ClientIdTrustConfiguration(),
        beforeCredentialsUsed,
    )

    suspend fun presentCredentialWithTrust(
        wallet: Wallet,
        request: PresentCredentialRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    ): WalletPresentResult = presentCredentialWithTrust(
        wallet, request, holderPoliciesToRun = null, onEvent, transactionDataTypeRegistry,
        clientIdTrustConfiguration, beforeCredentialsUsed, expectedRequestObjectAudience, unsignedRequestObjectPolicy,
    )

    /** When requested and supplied, [holderPoliciesToRun] must allow the selected stored credentials. */
    suspend fun presentCredentialWithTrust(
        wallet: Wallet,
        request: PresentCredentialRequest,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    ): WalletPresentResult {
        val keyMaterial = request.key?.key?.let { WalletKeyStoreEntry(it.getKeyId(), it, null) }
            ?: wallet.resolveKeyMaterial(request.keyId, setOf(KeyUsage.SIGN))
            ?: throw WalletSigningKeyUnavailableException("No key available: wallet has no keyStores, no staticKey, and no keyId was specified")

        onEvent(WalletSessionEvent.presentation_request_parsed)

        val result = wallet.presentWithKeyMaterial(
            keyMaterial = keyMaterial,
            requestedDid = request.did,
            presentationRequestUrl = request.requestUrl,
            selectCredentialsForQuery = { query ->
                // Each selection pass reads, parses and matches the wallet's credentials again.
                val selectionStart = TimeSource.Monotonic.markNow()
                selectPresentableFromStores(wallet, query)
                    .also {
                        log.debug { "DCQL selection pass took ${selectionStart.elapsedNow()}" }
                        onEvent(WalletSessionEvent.presentation_credentials_selected)
                    }
            },
            runPolicies = request.runPolicies,
            holderPoliciesToRun = holderPoliciesToRun,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            clientIdTrustConfiguration = clientIdTrustConfiguration,
            beforeCredentialsUsed = beforeCredentialsUsed,
            expectedRequestObjectAudience = expectedRequestObjectAudience,
            unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        )

        return result.emitPresentationOutcome(onEvent)
    }

    /**
     * Isolated (stateless) presentation: caller supplies credentials inline.
     */
    suspend fun presentCredentialIsolated(
        wallet: Wallet,
        request: PresentCredentialIsolatedRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
    ): WalletPresentResult = presentCredentialIsolated(
        wallet, request, onEvent, TransactionDataTypeRegistry(), beforeCredentialsUsed = {},
    )

    suspend fun presentCredentialIsolated(
        wallet: Wallet,
        request: PresentCredentialIsolatedRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        beforeCredentialsUsed: suspend (Int) -> Unit,
    ): WalletPresentResult = presentCredentialIsolated(
        wallet, request, onEvent, TransactionDataTypeRegistry(), beforeCredentialsUsed,
    )

    suspend fun presentCredentialIsolated(
        wallet: Wallet,
        request: PresentCredentialIsolatedRequest,
        // Defaulted so a caller that only cares about transaction data need not opt into session
        // notifications, matching every other overload here.
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
    ): WalletPresentResult = presentCredentialIsolatedWithTrust(
        wallet,
        request,
        onEvent,
        transactionDataTypeRegistry,
        ClientIdTrustConfiguration(),
    )

    suspend fun presentCredentialIsolated(
        wallet: Wallet,
        request: PresentCredentialIsolatedRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        beforeCredentialsUsed: suspend (Int) -> Unit,
    ): WalletPresentResult = presentCredentialIsolatedWithTrust(
        wallet,
        request,
        onEvent,
        transactionDataTypeRegistry,
        ClientIdTrustConfiguration(),
        beforeCredentialsUsed,
    )

    suspend fun presentCredentialIsolatedWithTrust(
        wallet: Wallet,
        request: PresentCredentialIsolatedRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    ): WalletPresentResult = presentCredentialIsolatedWithTrust(
        wallet, request, holderPoliciesToRun = null, onEvent, transactionDataTypeRegistry,
        clientIdTrustConfiguration, beforeCredentialsUsed, expectedRequestObjectAudience, unsignedRequestObjectPolicy,
    )

    /** When supplied, [holderPoliciesToRun] must allow the selected inline credentials. */
    suspend fun presentCredentialIsolatedWithTrust(
        wallet: Wallet,
        request: PresentCredentialIsolatedRequest,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    ): WalletPresentResult {
        val keyMaterial = request.key?.key?.let { WalletKeyStoreEntry(it.getKeyId(), it, null) }
            ?: wallet.resolveKeyMaterial(request.keyId, setOf(KeyUsage.SIGN))
            ?: throw WalletSigningKeyUnavailableException("No key available for isolated presentation")

        onEvent(WalletSessionEvent.presentation_request_parsed)

        val isolatedCredentialsById = request.credentials.mapIndexed { idx, stored -> idx.toString() to stored }.toMap()

        val result = wallet.presentWithKeyMaterial(
            keyMaterial = keyMaterial,
            requestedDid = request.did,
            isolated = isolatedCredentialsById,
            presentationRequestUrl = request.requestUrl,
            selectCredentialsForQuery = { query ->
                val candidates = isolatedCredentialsById.mapNotNull { (id, stored) -> stored.toDcqlCandidate(id, query) }
                DcqlMatcher.match(query, candidates.map { it.credential }, candidates.matchingContext()).getOrThrow()
                    .also { onEvent(WalletSessionEvent.presentation_credentials_selected) }
            },
            runPolicies = holderPoliciesToRun != null,
            holderPoliciesToRun = holderPoliciesToRun,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            clientIdTrustConfiguration = clientIdTrustConfiguration,
            beforeCredentialsUsed = beforeCredentialsUsed,
            expectedRequestObjectAudience = expectedRequestObjectAudience,
            unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        )

        return result.emitPresentationOutcome(onEvent)
    }

    suspend fun previewPresentation(
        wallet: Wallet,
        request: PreviewPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
    ): PreviewPresentationResult = previewPresentationWithTrust(
        wallet,
        request,
        onEvent,
        transactionDataTypeRegistry,
        ClientIdTrustConfiguration(),
    )

    suspend fun previewPresentationWithTrust(
        wallet: Wallet,
        request: PreviewPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    ): PreviewPresentationResult {
        // Selected once up front so advertised wallet metadata, request validation and the retained
        // preview all refer to the same key, but only *required* where a key is genuinely needed: a
        // request that fails resolution or client-ID trust validation must report that failure rather
        // than a wallet-local missing-key condition.
        val executionKey = resolvePreviewKeyMaterial(wallet, request).requiredOnUse()
        return previewPresentation(
            wallet = wallet,
            request = request,
            executionKey = executionKey,
            onEvent = onEvent,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            resolveAuthorizationRequest = { requestUrl ->
                resolveAuthorizationRequest(
                    { executionKey().presentationCapabilities() },
                    requestUrl,
                    clientIdTrustConfiguration,
                    expectedRequestObjectAudience,
                    unsignedRequestObjectPolicy,
                )
            },
        )
    }

    /**
     * Stateless consent preview for HTTP APIs: same resolution/validation/matching as
     * [previewPresentation], but does not retain a preview handle or server-side session.
     *
     * Uses [PreviewPresentationRequest.keyId] (or the wallet default) for capability advertisement
     * and format validation. The resolved key id is returned on [StatelessPreviewPresentationResult.Ready]
     * and must be passed to [buildVpToken] as [BuildVpTokenRequest.keyId].
     */
    suspend fun previewPresentationStateless(
        wallet: Wallet,
        request: PreviewPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolveAuthorizationRequest: (suspend (Url) -> ResolvedAuthorizationRequest)? = null,
    ): StatelessPreviewPresentationResult {
        val keyMaterial = resolvePreviewKeyMaterial(wallet, request).requiredOnUse()
        val resolveRequest = resolveAuthorizationRequest ?: { requestUrl ->
            this@WalletPresentationHandler.resolveAuthorizationRequest(
                { keyMaterial().presentationCapabilities() },
                requestUrl,
                clientIdTrustConfiguration,
                expectedRequestObjectAudience,
                unsignedRequestObjectPolicy,
            )
        }
        onEvent(WalletSessionEvent.presentation_request_parsed)
        val resolvedAuthorizationRequest = resolveRequest(request.requestUrl)
        val authorizationRequest = resolvedAuthorizationRequest.authorizationRequest
        val validation = PresentationRequestValidator.validate(
            resolvedRequest = resolvedAuthorizationRequest,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            formatCapabilities = { keyMaterial().presentationCapabilities() },
        )
        if (validation is PresentationRequestValidationResult.Invalid) {
            return StatelessPreviewPresentationResult.Invalid(
                authorizationRequest = authorizationRequest,
                error = validation.error,
            )
        }
        val valid = validation as PresentationRequestValidationResult.Valid
        val query = requireNotNull(authorizationRequest.dcqlQuery)
        val transactionData = valid.transactionData.map { decoded ->
            PresentationTransactionDataItem(
                type = decoded.transactionData.type,
                credentialQueryIds = decoded.transactionData.credentialIds,
                rawJson = decoded.rawJson,
                details = decoded.details,
            )
        }
        val responseEncryption = ResponseEncryption.resolveCrypto2(resolvedAuthorizationRequest)?.metadata()
        val storedById = wallet.streamAllCredentials().toList().associateBy { it.id }
        val holderKeyEligibility = selectHolderKeyEligibleFromSnapshot(
            wallet = wallet,
            query = query,
            storedById = storedById,
        )
        val matched = holderKeyEligibility.matched
        val availableCredentialQueryIds = matched.filterValues { it.isNotEmpty() }.keys
        val availabilityError = PresentationRequestValidator.validateTransactionDataCredentialAvailability(
            transactionData = valid.transactionData,
            availableCredentialQueryIds = availableCredentialQueryIds,
        ) ?: PresentationRequestValidator.validateCredentialAvailability(
            query = query,
            availableCredentialQueryIds = availableCredentialQueryIds,
        )
        if (availabilityError != null) {
            holderKeyEligibility.bindingFailureForUnavailablePresentation(
                transactionDataCredentialIdGroups = valid.transactionData.map { it.transactionData.credentialIds },
                requirements = query.requiredCredentialRequirements(),
                availableCredentialQueryIds = availableCredentialQueryIds,
            )?.let { throw it }
            PresentationRequestValidator.requireErrorResponseCanBeSent(resolvedAuthorizationRequest, availabilityError)
            return StatelessPreviewPresentationResult.Invalid(
                authorizationRequest = authorizationRequest,
                error = availabilityError,
            )
        }
        onEvent(WalletSessionEvent.presentation_credentials_selected)
        val credentialOptions = matched.flatMap { (queryId, results) ->
            results.map { result ->
                val raw = result.credential as RawDcqlCredential
                val stored = storedById[raw.id]
                    ?: throw ClientStateConflictException("Credential '${raw.id}' disappeared while building presentation preview")
                val credential = stored.credential
                PresentationCredentialOption(
                    queryId = queryId,
                    credentialId = stored.id,
                    multiple = result.originalQuery.multiple,
                    format = credential.format,
                    issuer = credential.issuer,
                    subject = credential.subject,
                    label = stored.label,
                    credentialData = credential.credentialData,
                    disclosures = result.toPresentationDisclosures(),
                    metadata = stored.metadata,
                )
            }
        }
        return StatelessPreviewPresentationResult.Ready(
            authorizationRequest = authorizationRequest,
            keyId = keyMaterial().keyId,
            responseEncryption = responseEncryption,
            credentialOptions = credentialOptions,
            credentialRequirements = query.requiredCredentialRequirements(),
            transactionData = transactionData,
        )
    }

    internal suspend fun previewPresentation(
        wallet: Wallet,
        request: PreviewPresentationRequest,
        executionKey: () -> WalletKeyStoreEntry,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        resolveAuthorizationRequest: suspend (Url) -> ResolvedAuthorizationRequest,
    ): PreviewPresentationResult {
        onEvent(WalletSessionEvent.presentation_request_parsed)
        val resolvedAuthorizationRequest = resolveAuthorizationRequest(request.requestUrl)
        val authorizationRequest = resolvedAuthorizationRequest.authorizationRequest
        val validation = PresentationRequestValidator.validate(
            resolvedRequest = resolvedAuthorizationRequest,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            formatCapabilities = { executionKey().presentationCapabilities() },
        )
        if (validation is PresentationRequestValidationResult.Invalid) {
            val handle = rememberPreviewedAuthorizationRequest(
                wallet = wallet,
                preview = PreviewedPresentation.Invalid(
                    owner = wallet,
                    requestUrl = request.requestUrl,
                    resolvedAuthorizationRequest = resolvedAuthorizationRequest,
                    error = validation.error,
                ),
            )
            return PreviewPresentationResult.Invalid(handle, resolvedAuthorizationRequest, validation.error)
        }

        val valid = validation as PresentationRequestValidationResult.Valid
        val query = requireNotNull(authorizationRequest.dcqlQuery)
        val transactionData = valid.transactionData.map { decoded ->
            PresentationTransactionDataItem(
                type = decoded.transactionData.type,
                credentialQueryIds = decoded.transactionData.credentialIds,
                rawJson = decoded.rawJson,
                details = decoded.details,
            )
        }
        val responseEncryption = ResponseEncryption.resolveCrypto2(resolvedAuthorizationRequest)?.metadata()
        val storedById = wallet.streamAllCredentials().toList().associateBy { it.id }
        val holderKeyEligibility = selectHolderKeyEligibleFromSnapshot(
            wallet = wallet,
            query = query,
            storedById = storedById,
        )
        val matched = holderKeyEligibility.matched
        val availableCredentialQueryIds = matched.filterValues { it.isNotEmpty() }.keys
        val availabilityError = PresentationRequestValidator.validateTransactionDataCredentialAvailability(
            transactionData = valid.transactionData,
            availableCredentialQueryIds = availableCredentialQueryIds,
        ) ?: PresentationRequestValidator.validateCredentialAvailability(
            query = query,
            availableCredentialQueryIds = availableCredentialQueryIds,
        )
        if (availabilityError != null) {
            holderKeyEligibility.bindingFailureForUnavailablePresentation(
                transactionDataCredentialIdGroups = valid.transactionData.map { it.transactionData.credentialIds },
                requirements = query.requiredCredentialRequirements(),
                availableCredentialQueryIds = availableCredentialQueryIds,
            )?.let { throw it }
            PresentationRequestValidator.requireErrorResponseCanBeSent(resolvedAuthorizationRequest, availabilityError)
            val handle = rememberPreviewedAuthorizationRequest(
                wallet = wallet,
                preview = PreviewedPresentation.Invalid(
                    owner = wallet,
                    requestUrl = request.requestUrl,
                    resolvedAuthorizationRequest = resolvedAuthorizationRequest,
                    error = availabilityError,
                ),
            )
            return PreviewPresentationResult.Invalid(handle, resolvedAuthorizationRequest, availabilityError)
        }
        onEvent(WalletSessionEvent.presentation_credentials_selected)
        val credentialOptions = matched.flatMap { (queryId, results) ->
            results.map { result ->
                val raw = result.credential as RawDcqlCredential
                val stored = storedById[raw.id] ?: throw ClientStateConflictException("Credential '${raw.id}' disappeared while building presentation preview")
                val credential = stored.credential
                PresentationCredentialOption(
                    queryId = queryId,
                    credentialId = stored.id,
                    multiple = result.originalQuery.multiple,
                    format = credential.format,
                    issuer = credential.issuer,
                    subject = credential.subject,
                    label = stored.label,
                    credentialData = credential.credentialData,
                    disclosures = result.toPresentationDisclosures(),
                    metadata = stored.metadata,
                )
            }
        }
        val handle = rememberPreviewedAuthorizationRequest(
            wallet = wallet,
            preview = PreviewedPresentation.Ready(
                owner = wallet,
                requestUrl = request.requestUrl,
                resolvedAuthorizationRequest = resolvedAuthorizationRequest,
                keyId = executionKey().keyId,
            ),
        )
        return PreviewPresentationResult.Ready(
            handle = handle,
            resolvedAuthorizationRequest = resolvedAuthorizationRequest,
            responseEncryption = responseEncryption,
            credentialRequirements = query.requiredCredentialRequirements(),
            credentialOptions = credentialOptions,
            transactionData = transactionData,
        )
    }

    suspend fun previewDcApiPresentation(
        wallet: Wallet,
        request: PreviewDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
    ): PreviewDcApiPresentationResult {
        onEvent(WalletSessionEvent.presentation_request_parsed)
        val resolvedRequest = DcApiWallet.resolveRequest(
            protocol = request.protocol,
            data = request.data,
            origin = request.origin,
            trustConfiguration = clientIdTrustConfiguration,
        )
        val authorizationRequest = resolvedRequest.authorizationRequest
        val keyMaterial = wallet.resolveKeyMaterial(keyId = null, crypto2Usages = setOf(KeyUsage.SIGN))
        val defaultCapabilities = keyMaterial?.presentationCapabilities()
            ?: WalletPresentationFormatRegistry.defaultCapabilities()
        val resolveMdocHolderKey = wallet.mdocHolderKeyResolver()
        // Structure and authentication are checked before any credential is read. Format
        // compatibility waits until the snapshot below: an mdoc is signed by its bound device
        // key, which can differ from the wallet default, so the default key alone must not
        // reject an mdoc-only request.
        val requestForValidation = ResolvedAuthorizationRequest.Plain(
            authorizationRequest = authorizationRequest,
            client = AuthenticatedClientFacts(
                effectiveClientMetadata = resolvedRequest.effectiveClientMetadata,
                responseDestinationAuthenticated = true,
                boundResponseDestination = resolvedRequest.origin,
            ),
        )
        val validation = PresentationRequestValidator.validate(
            resolvedRequest = requestForValidation,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            formatCapabilities = null,
            transport = PresentationValidationTransport.DigitalCredentialsApi,
        )
        if (validation is PresentationRequestValidationResult.Invalid) {
            throw IllegalArgumentException(validation.error.message)
        }
        val valid = validation as PresentationRequestValidationResult.Valid
        val query = requireNotNull(authorizationRequest.dcqlQuery)
        val transactionDataItems = valid.transactionData
        // response_mode=dc_api.jwt is unanswerable without usable verifier encryption metadata, and
        // the mdoc session transcript is thumbprinted from the same key. Resolving it here rather
        // than at response-build time means an unusable configuration is rejected before any
        // credential is read, so a verifier cannot get a consent dialog - and the disclosure of what
        // the wallet holds that comes with it - for a request it could never have received an answer
        // to. The value is not retained: submission re-resolves it from the same immutable retained
        // Authorization Request, so there is nothing to keep in sync.
        if (authorizationRequest.responseMode == OpenID4VPResponseMode.DC_API_JWT) {
            val encryption = requireNotNull(ResponseEncryption.resolveCrypto2(resolvedRequest)) {
                "response_mode=dc_api.jwt requires client_metadata response-encryption keys"
            }
            // Thumbprinting is what canonicalizes the published coordinates, and it is the same value
            // the mdoc session transcript binds to, so taking it here rejects key material that is
            // well-formed enough to be selected but cannot actually be encrypted to.
            encryption.thumbprint()
        }
        val storedCredentials = wallet.presentationCredentials(request.eligibleCredentialIds)
        val formatCapabilities = defaultCapabilities.withBoundMdocDeviceAuthentication(
            stored = storedCredentials,
            resolveMdocHolderKey = resolveMdocHolderKey,
        )
        val formatValidation = PresentationRequestValidator.validate(
            resolvedRequest = requestForValidation,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            formatCapabilities = { formatCapabilities },
            transport = PresentationValidationTransport.DigitalCredentialsApi,
        )
        if (formatValidation is PresentationRequestValidationResult.Invalid) {
            throw IllegalArgumentException(formatValidation.error.message)
        }
        val storedById = storedCredentials.associateBy { it.id }
        val holderKeyEligibility = selectHolderKeyEligibleFromSnapshot(
            wallet = wallet,
            query = query,
            storedById = storedById,
        )
        val matched = holderKeyEligibility.matched
        onEvent(WalletSessionEvent.presentation_credentials_selected)
        val credentialOptions = matched.flatMap { (queryId, results) ->
            results.map { result ->
                val raw = result.credential as RawDcqlCredential
                val stored = storedById[raw.id]
                    ?: throw ClientStateConflictException("Credential '${raw.id}' disappeared while building DC API presentation preview")
                PresentationCredentialOption(
                    queryId = queryId,
                    credentialId = stored.id,
                    multiple = result.originalQuery.multiple,
                    format = stored.credential.format,
                    issuer = stored.credential.issuer,
                    subject = stored.credential.subject,
                    label = stored.label,
                    credentialData = stored.credential.credentialData,
                    disclosures = result.toPresentationDisclosures(),
                    metadata = stored.metadata,
                )
            }
        }.compatibleWithVerifierFormats(
            verifierFormats = resolvedRequest.effectiveClientMetadata?.vpFormatsSupported,
        ) { option ->
            val format = WalletPresentationFormatRegistry.resolve(option.format)
            if (format != WalletPresentationFormatRegistry.SupportedFormat.MSO_MDOC) {
                defaultCapabilities
            } else {
                val stored = storedById[option.credentialId] ?: return@compatibleWithVerifierFormats null
                runCatching {
                    WalletPresentationFormatRegistry.capabilitiesFromKeys(
                        listOf(resolveMdocHolderKey(option.credentialId, stored.credential)),
                    )
                }.getOrNull()
            }
        }
        val credentialRequirements = query.requiredCredentialRequirements()
        val offeredQueryIds = credentialOptions.mapTo(mutableSetOf()) { it.queryId }
        val transactionAvailabilityError = PresentationRequestValidator.validateTransactionDataCredentialAvailability(
            transactionData = transactionDataItems,
            availableCredentialQueryIds = offeredQueryIds,
        )
        if (transactionAvailabilityError != null) {
            holderKeyEligibility.bindingFailureForUnavailableTransactionData(
                credentialIdGroups = transactionDataItems.map { it.transactionData.credentialIds },
                availableCredentialQueryIds = offeredQueryIds,
            )?.let { throw it }
            throw IllegalArgumentException(transactionAvailabilityError.message)
        }
        if (!credentialRequirements.satisfiedBy(offeredQueryIds)) {
            holderKeyEligibility.bindingFailureForUnsatisfiedRequirements(
                requirements = credentialRequirements,
                availableCredentialQueryIds = offeredQueryIds,
            )?.let { throw it }
        }
        if (credentialOptions.isEmpty()) {
            holderKeyEligibility.firstBindingFailure()?.let { throw it }
        }
        require(credentialOptions.isNotEmpty() && credentialRequirements.satisfiedBy(offeredQueryIds)) {
            "The selected registry entries no longer satisfy this request"
        }
        val requestId = rememberPreviewedDcApiRequest(
            wallet = wallet,
            request = resolvedRequest,
            allowedCredentialIds = credentialOptions.mapTo(mutableSetOf()) { it.credentialId },
        )

        return PreviewDcApiPresentationResult(
            requestId = requestId,
            resolvedRequest = resolvedRequest,
            credentialRequirements = credentialRequirements,
            credentialOptions = credentialOptions,
            transactionData = transactionDataItems.map { decoded ->
                PresentationTransactionDataItem(
                    type = decoded.transactionData.type,
                    credentialQueryIds = decoded.transactionData.credentialIds,
                    rawJson = decoded.rawJson,
                    details = decoded.details,
                )
            },
        )
    }

    /** Captures the complete remote disclosure under one exclusive preview lease. */
    suspend fun retainPresentationReview(
        wallet: Wallet, selection: SubmitPresentationRequest, policy: PaymentConsentPolicy,
    ): RetainedPresentationReview = previewedAuthorizationRequests.prepare(wallet.id, selection.previewHandle.value) { preview ->
        require(preview is PreviewedPresentation.Ready && preview.owner === wallet) { "Presentation belongs to another wallet instance" }
        preview.review = null
        require(selection.keyId == null || selection.keyId == preview.keyId) { "The signing key must match the preview" }
        val request = selection.copy(selectedCredentialOptions = selection.selectedCredentialOptions.toList(),
            selectedDisclosureOptions = selection.selectedDisclosureOptions?.toList())
        val authorization = preview.resolvedAuthorizationRequest.authorizationRequest
        val query = requireNotNull(authorization.dcqlQuery)
        suspend fun currentSelection() = selectReviewedCredentials(wallet, query, request.selectedCredentialOptions, request.selectedDisclosureOptions)
        val selected = currentSelection()
        validateSelectedTransactionDataCredentials(authorization.transactionData.orEmpty(), selected.matches.keys)
        val claims = preparePresentationReview(selected.matches)
        val identities = selected.credentialIdentities()
        val metadata = selected.typeMetadataSnapshots.mapValues { it.value.toString() }
        val did = request.did ?: wallet.defaultDid()
        val key = requireNotNull(wallet.resolveKeyMaterial(preview.keyId, setOf(KeyUsage.SIGN))) { "Reviewed signing key is unavailable" }
        val thumbprint = key.publicKeyThumbprint()
        val ids = request.selectedCredentialOptions.mapTo(mutableSetOf()) { it.credentialId }
        val statusService = wallet.credentialStatuses()
        val snapshot = statusService.snapshot()
        val statuses = snapshot.credentials.filter { it.reference.credentialId in ids }
        val statusGuard = statusService.reviewGuard(ids, statuses.associate { it.reference.credentialId to it.presentation.advisoryRevision })
        statusGuard.check()
        val payment = preview.paymentConsent.prepare(authorization, selected.matches, request.selectedCredentialOptions,
            request.selectedDisclosureOptions, key, policy, holderDid = did,
            requiresUnsignedRequestWarning = preview.resolvedAuthorizationRequest !is ResolvedAuthorizationRequest.AuthenticatedRequestObject,
            typeMetadataSnapshots = selected.typeMetadataSnapshots)
        val guard = PresentationReviewGuard {
            statusGuard.check()
            val currentKey = wallet.resolveKeyMaterial(preview.keyId, setOf(KeyUsage.SIGN))
            if (currentKey == null || currentKey.publicKeyThumbprint() != thumbprint || (request.did ?: wallet.defaultDid()) != did)
                throw PresentationReviewChangedException()
            val current = try {
                currentSelection()
            } catch (_: IllegalArgumentException) {
                throw PresentationReviewChangedException()
            } catch (failure: IllegalStateException) {
                if (failure is CancellationException) throw failure
                throw PresentationReviewChangedException()
            }
            if (current.credentialIdentities() != identities || current.typeMetadataSnapshots.mapValues { it.value.toString() } != metadata ||
                preparePresentationReview(current.matches).credentials != claims.credentials) throw PresentationReviewChangedException()
            preview.paymentConsent.confirm(payment?.revision, authorization, current.matches, request.selectedCredentialOptions,
                request.selectedDisclosureOptions, currentKey, policy, holderDid = did, consume = false)
        }
        RetainedPresentationReview(claims, WalletCredentialStatusSnapshot(snapshot.evaluatedAt, statuses), payment, wallet, request.copy(paymentConsentRevision = payment?.revision), guard)
            .also { preview.review = it }
    }

    private fun CredentialSelection.credentialIdentities(): Map<String, List<Pair<String, String>>> =
        matches.mapValues { (_, results) -> results.map { match ->
            val raw = match.credential as RawDcqlCredential
            val credential = raw.originalCredential as DigitalCredential
            raw.id to ((credential as? SdJwtCredential)?.signedWithDisclosures ?: credential.signed ?: credential.credentialData.toString())
        } }

    /** Recomputes effective claims under the existing preview lease without signing or consuming it. */
    suspend fun reviewPresentation(
        wallet: Wallet,
        request: SubmitPresentationRequest,
    ): PreparedPresentationReview = previewedAuthorizationRequests.prepare(wallet.id, request.previewHandle.value) { preview ->
        require(preview is PreviewedPresentation.Ready) { "Cannot review an invalid presentation" }
        require(request.keyId == null || request.keyId == preview.keyId) { "The signing key must match the reviewed key" }
        val authorization = preview.resolvedAuthorizationRequest.authorizationRequest
        val selected = selectReviewedCredentials(wallet, requireNotNull(authorization.dcqlQuery),
            request.selectedCredentialOptions, request.selectedDisclosureOptions)
        validateSelectedTransactionDataCredentials(authorization.transactionData.orEmpty(), selected.matches.keys)
        wallet.reviewHolders(authorization, preview.keyId, request.did, selected.matches)
        preparePresentationReview(selected.matches)
    }

    /** Selection review for a wallet-bound Digital Credentials API request; does not consume it. */
    suspend fun reviewDcApiPresentation(
        wallet: Wallet,
        request: SubmitDcApiPresentationRequest,
    ): PreparedPresentationReview = previewedDcApiRequests.prepare(wallet.id, request.requestId) { preview ->
        require(request.selectedCredentialOptions.all { it.credentialId in preview.allowedCredentialIds }) {
            "A selected credential was not offered by the retained Digital Credentials preview"
        }
        val authorization = preview.request.authorizationRequest
        val selected = selectReviewedCredentials(wallet, requireNotNull(authorization.dcqlQuery),
            request.selectedCredentialOptions, request.selectedDisclosureOptions)
        validateSelectedTransactionDataCredentials(authorization.transactionData.orEmpty(), selected.matches.keys)
        wallet.reviewHolders(authorization, null, request.did, selected.matches)
        preparePresentationReview(selected.matches)
    }

    /** Prepares metadata-driven consent under the retained URL preview's exclusive lease. */
    suspend fun preparePaymentConsent(
        wallet: Wallet,
        request: SubmitPresentationRequest,
        policy: PaymentConsentPolicy,
    ): PreparedPaymentConsent? = previewedAuthorizationRequests.prepare(wallet.id, request.previewHandle.value) { preview ->
        require(preview is PreviewedPresentation.Ready) { "Cannot prepare an invalid presentation" }
        require(request.keyId == null || request.keyId == preview.keyId) { "The signing key must match the reviewed key" }
        val authorization = preview.resolvedAuthorizationRequest.authorizationRequest
        val key = wallet.resolveKeyMaterial(preview.keyId, setOf(KeyUsage.SIGN)) ?: throw ClientStateConflictException("Reviewed signing key is unavailable")
        val selected = selectReviewedCredentials(wallet, requireNotNull(authorization.dcqlQuery),
            request.selectedCredentialOptions, request.selectedDisclosureOptions)
        validateSelectedTransactionDataCredentials(authorization.transactionData.orEmpty(), selected.matches.keys)
        preview.paymentConsent.prepare(authorization, selected.matches, request.selectedCredentialOptions,
            request.selectedDisclosureOptions, key, policy,
            holderDid = request.did ?: wallet.defaultDid(),
            requiresUnsignedRequestWarning = preview.resolvedAuthorizationRequest !is ResolvedAuthorizationRequest.AuthenticatedRequestObject,
            typeMetadataSnapshots = selected.typeMetadataSnapshots)
    }

    /** Prepares metadata-driven consent for an existing DC API preview without consuming it. */
    suspend fun prepareDcApiPaymentConsent(
        wallet: Wallet,
        request: SubmitDcApiPresentationRequest,
        policy: PaymentConsentPolicy,
    ): PreparedPaymentConsent? = previewedDcApiRequests.prepare(wallet.id, request.requestId) { preview ->
        require(request.selectedCredentialOptions.all { it.credentialId in preview.allowedCredentialIds }) {
            "A selected credential was not offered by the retained Digital Credentials preview"
        }
        val authorization = preview.request.authorizationRequest
        val key = wallet.resolveKeyMaterial(null, setOf(KeyUsage.SIGN)) ?: throw WalletSigningKeyUnavailableException("Signing key is unavailable")
        val selected = selectReviewedCredentials(wallet, requireNotNull(authorization.dcqlQuery),
            request.selectedCredentialOptions, request.selectedDisclosureOptions)
        validateSelectedTransactionDataCredentials(authorization.transactionData.orEmpty(), selected.matches.keys)
        preview.paymentConsent.prepare(authorization, selected.matches, request.selectedCredentialOptions,
            request.selectedDisclosureOptions, key, policy,
            holderDid = request.did ?: wallet.defaultDid(),
            requiresUnsignedRequestWarning = preview.request.protocol == DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED,
            typeMetadataSnapshots = selected.typeMetadataSnapshots)
    }

    /** Dismissal cancels any active DC API authorization and invalidates its consent. */
    suspend fun discardDcApiPreview(wallet: Wallet, requestId: String) {
        previewedDcApiRequests.discard(wallet.id, requestId)
    }

    // A null selection means discovery. Once selected, re-read only those records for each review or submission.
    private suspend fun Wallet.presentationCredentials(ids: Set<String>?): List<StoredCredential> =
        if (ids == null) streamAllCredentials().toList()
        else credentialStores.flatMap { store ->
            // DCQL can keep only the first match. Preserve store order when several IDs are eligible.
            val orderedIds = when {
                ids.size <= 1 -> ids
                store is WalletCredentialIdIndex -> store.orderedCredentialIds().filter { it in ids }
                else -> return@flatMap store.listCredentials().filter { it.id in ids }.toList()
            }
            orderedIds.mapNotNull { id -> store.getCredential(id)?.also { require(it.id == id) } }
        }

    private suspend fun selectReviewedCredentials(
        wallet: Wallet,
        query: DcqlQuery,
        credentials: List<PresentationCredentialSelection>,
        disclosures: List<PresentationDisclosureSelection>?,
    ): CredentialSelection {
        credentials.requireValidPresentationCredentialSelection()
        val requirements = query.requiredCredentialRequirements()
        require(requirements.satisfiedBy(credentials.mapTo(mutableSetOf()) { it.queryId })) {
            "Selected credentials do not satisfy the presentation requirements"
        }
        val ids = credentials.mapTo(linkedSetOf()) { it.credentialId }
        val selection = selectFromSnapshot(wallet, query, wallet.presentationCredentials(ids), useWalletCredentialIds = true)
        val selected = selection.matches.selectCredentialOptions(credentials, disclosures)
        require(requirements.satisfiedBy(selected.keys)) { "Selected credentials no longer match the presentation requirements" }
        return selection.copy(matches = selected)
    }

    suspend fun submitPresentation(
        wallet: Wallet,
        request: SubmitPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
    ): WalletPresentResult = submitPresentation(
        wallet = wallet,
        request = request,
        onEvent = onEvent,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        scaAuthorizer = null,
    )

    suspend fun submitStatusReviewedPresentation(
        wallet: Wallet, request: SubmitPresentationRequest,
        reviewedStatus: Map<String, String>,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        scaAuthorizer: WalletScaPresentationAuthorizer? = null,
        paymentConsentPolicy: PaymentConsentPolicy? = null,
    ): WalletPresentResult {
        val submission = request.copy(
            selectedCredentialOptions = request.selectedCredentialOptions.toList(),
            selectedDisclosureOptions = request.selectedDisclosureOptions?.toList(),
        )
        val revisions = reviewedStatus.toMap()
        val guard = wallet.credentialStatuses().reviewGuard(
            submission.selectedCredentialOptions.mapTo(mutableSetOf()) { it.credentialId }, revisions)
        guard.check()
        return withContext(guard) {
            submitPresentation(wallet, submission, onEvent, transactionDataTypeRegistry, scaAuthorizer, paymentConsentPolicy)
        }
    }

    suspend fun submitPresentation(
        wallet: Wallet,
        request: SubmitPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        scaAuthorizer: WalletScaPresentationAuthorizer?,
        paymentConsentPolicy: PaymentConsentPolicy? = null,
    ): WalletPresentResult = submitResolvedPresentation(wallet, request, onEvent, transactionDataTypeRegistry, scaAuthorizer, paymentConsentPolicy, null)

    /** Submits precisely the wallet-issued review with freshness checks before signing and delivery. */
    suspend fun submitReviewedPresentation(
        wallet: Wallet, review: RetainedPresentationReview,
        transactionDataTypeRegistry: TransactionDataTypeRegistry, scaAuthorizer: WalletScaPresentationAuthorizer?,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
    ): WalletPresentResult {
        require(review.owner === wallet) { "Review belongs to another wallet instance" }
        return withContext(review.guard) {
            submitResolvedPresentation(wallet, review.request, onEvent, transactionDataTypeRegistry, scaAuthorizer, null, review)
        }
    }

    private suspend fun submitResolvedPresentation(
        wallet: Wallet, request: SubmitPresentationRequest, onEvent: suspend (WalletSessionEvent) -> Unit,
        transactionDataTypeRegistry: TransactionDataTypeRegistry, scaAuthorizer: WalletScaPresentationAuthorizer?,
        paymentConsentPolicy: PaymentConsentPolicy?, review: RetainedPresentationReview?,
    ): WalletPresentResult {
        request.selectedCredentialOptions.requireValidPresentationCredentialSelection()
        val statusReviewed = currentCoroutineContext()[PresentationReviewGuard] != null
        suspend fun execute(block: suspend (PreviewedPresentation) -> WalletPresentResult): WalletPresentResult =
            if (statusReviewed) previewedAuthorizationRequests.useStatusReviewedOnce(wallet.id, request.previewHandle.value, validate = {
                if (review != null && (it as? PreviewedPresentation.Ready)?.review !== review) throw PresentationReviewChangedException()
            }, block = block)
            else previewedAuthorizationRequests.useOnce(wallet.id, request.previewHandle.value, validate = { cached ->
                require(cached is PreviewedPresentation.Ready) { "Cannot submit an invalid presentation request; reject it or dismiss it locally" }
            }, block = block)
        return execute { preview ->
            review?.guard?.check()
            val ready = preview as? PreviewedPresentation.Ready
                ?: error("Unexpected presentation preview state")
            require(request.keyId == null || request.keyId == ready.keyId) { "The signing key must match the reviewed key" }
            val resolvedAuthorizationRequest = ready.resolvedAuthorizationRequest
            // Sign with exactly the key the request was validated against during preview.
            val keyMaterial = wallet.resolveKeyMaterial(ready.keyId, setOf(KeyUsage.SIGN))
                ?: throw ClientStateConflictException("Key '${ready.keyId}' selected while previewing is no longer available")
            val selectedQueryIds = request.selectedCredentialOptions.mapTo(mutableSetOf()) { it.queryId }
            validateSelectedTransactionDataCredentials(
                resolvedAuthorizationRequest.authorizationRequest.transactionData.orEmpty(),
                selectedQueryIds,
            )

            onEvent(WalletSessionEvent.presentation_request_parsed)

            val selected = selectReviewedCredentials(wallet, requireNotNull(resolvedAuthorizationRequest.authorizationRequest.dcqlQuery),
                request.selectedCredentialOptions, request.selectedDisclosureOptions)
            paymentConsentPolicy?.let { policy ->
                ready.paymentConsent.confirm(request.paymentConsentRevision, resolvedAuthorizationRequest.authorizationRequest,
                    selected.matches, request.selectedCredentialOptions, request.selectedDisclosureOptions, keyMaterial, policy,
                    holderDid = request.did ?: wallet.defaultDid())
            }

            val result = wallet.presentWithKeyMaterial(
                keyMaterial = keyMaterial,
                requestedDid = request.did,
                presentationRequestUrl = preview.requestUrl,
                resolvedAuthorizationRequest = resolvedAuthorizationRequest,
                selectCredentialsForQuery = {
                    onEvent(WalletSessionEvent.presentation_credentials_selected)
                    selected.matches
                },
                runPolicies = request.runPolicies,
                transactionDataTypeRegistry = transactionDataTypeRegistry,
                scaAuthorizer = scaAuthorizer,
            )

            result.emitPresentationOutcome(onEvent)
        }
    }

    /**
     * Rejects exactly one reviewed presentation and atomically consumes its preview handle.
     */
    suspend fun rejectPresentation(
        wallet: Wallet,
        request: RejectPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
    ): WalletPresentResult = rejectPreview(wallet, request, onEvent) {}

    /** Rejects a preview issued by this exact open wallet instance. */
    suspend fun rejectInstancePresentation(
        wallet: Wallet,
        request: RejectPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
    ): WalletPresentResult = rejectPreview(wallet, request, onEvent) { require(it.owner === wallet) { "Preview belongs to another wallet instance" } }

    private suspend fun rejectPreview(
        wallet: Wallet,
        request: RejectPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        validateOwner: (PreviewedPresentation) -> Unit,
    ): WalletPresentResult {
        val preview = consumePreviewedAuthorizationRequest(wallet, request.previewHandle) { cached ->
            validateOwner(cached)
            val detectedCode = (cached as? PreviewedPresentation.Invalid)?.error?.code?.code
            require(detectedCode == null || request.errorCode == null || request.errorCode == detectedCode) {
                "The error code for an invalid presentation request is determined by the wallet"
            }
        }
        val authorizationRequest = preview.resolvedAuthorizationRequest.authorizationRequest
        val detectedError = (preview as? PreviewedPresentation.Invalid)?.error
        val errorCode = detectedError?.code?.code ?: request.errorCode
            ?: WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED.code
        PresentationRequestValidator.requireErrorResponseCanBeSent(preview.resolvedAuthorizationRequest)
        onEvent(WalletSessionEvent.presentation_request_parsed)

        val result = WalletPresentFunctionality2.walletRejectHandling(
            authorizationRequest = authorizationRequest,
            error = errorCode,
            errorDescription = request.errorDescription.takeIf { detectedError == null },
        )

        return result.emitPresentationOutcome(onEvent)
    }

    /**
     * Rejects a presentation by re-resolving [RejectPresentationByRequestUrlRequest.requestUrl].
     * No preview handle or server-side session is required.
     */
    suspend fun rejectPresentationByRequestUrl(
        request: RejectPresentationByRequestUrlRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    ): WalletPresentResult {
        val resolvedAuthorizationRequest = resolveAuthorizationRequest(
            { WalletPresentationFormatRegistry.defaultCapabilities() },
            request.requestUrl,
            clientIdTrustConfiguration,
            expectedRequestObjectAudience,
            unsignedRequestObjectPolicy,
        )
        PresentationRequestValidator.requireErrorResponseCanBeSent(resolvedAuthorizationRequest)
        onEvent(WalletSessionEvent.presentation_request_parsed)
        val errorCode = request.errorCode
            ?: WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED.code
        val result = WalletPresentFunctionality2.walletRejectHandling(
            authorizationRequest = resolvedAuthorizationRequest.authorizationRequest,
            error = errorCode,
            errorDescription = request.errorDescription,
        )
        return result.emitPresentationOutcome(onEvent)
    }

    private suspend fun Wallet.presentWithKeyMaterial(
        keyMaterial: WalletKeyStoreEntry,
        requestedDid: String?,
        isolated: Map<String, StoredCredential> = emptyMap(),
        presentationRequestUrl: Url,
        selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        runPolicies: Boolean?,
        holderPoliciesToRun: Flow<HolderPolicy>? = null,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        resolvedAuthorizationRequest: ResolvedAuthorizationRequest? = null,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        beforeCredentialsUsed: suspend (Int) -> Unit = {},
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        scaAuthorizer: WalletScaPresentationAuthorizer? = null,
    ): Result<WalletPresentResult> = WalletPresentFunctionality2.walletPresentHandlingWithKey(
        holderKey = keyMaterial.legacyKey,
        holderCrypto2Key = keyMaterial.crypto2Key,
        resolveHolders = { request, matches ->
            presentationKeys(keyMaterial, requestedDid, request, matches, scaAuthorizer, isolated)
        },
        presentationRequestUrl = presentationRequestUrl,
        selectCredentialsForQuery = selectCredentialsForQuery,
        holderPoliciesToRun = holderPoliciesToRun,
        runPolicies = runPolicies,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        legacyFallbackCallback = null,
        resolvedAuthorizationRequest = resolvedAuthorizationRequest,
        clientIdTrustConfiguration = clientIdTrustConfiguration,
        beforeCredentialsUsed = beforeCredentialsUsed,
        expectedRequestObjectAudience = expectedRequestObjectAudience,
        unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        scaAuthorizer = keyMaterial.crypto2Key?.let { scaAuthorizer?.forKey(it) },
    )

    private class InvalidHolderSelection(cause: IllegalArgumentException) : IllegalArgumentException(cause.message, cause)

    private suspend fun Wallet.reviewHolders(
        request: AuthorizationRequest, keyId: String?, did: String?,
        matches: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
    ) {
        if (holderDidPolicy !is HolderDidPolicy.OptIn) return
        if (request.responseType != OpenID4VPResponseType.VP_TOKEN_ID_TOKEN && matches.values.none { group ->
                group.any { needsHolderDid(it.credential.format) }
            }) return
        val key = resolveKeyMaterial(keyId, setOf(KeyUsage.SIGN))
            ?: throw ClientStateConflictException("Reviewed signing key is unavailable")
        presentationKeys(key, did, request, matches)
    }

    private fun needsHolderDid(format: String): Boolean =
        WalletPresentationFormatRegistry.resolve(format) == WalletPresentationFormatRegistry.SupportedFormat.JWT_VC_JSON

    private suspend fun Wallet.presentationKeys(
        defaultKey: WalletKeyStoreEntry,
        requestedDid: String?,
        request: AuthorizationRequest,
        matches: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        scaAuthorizer: WalletScaPresentationAuthorizer? = null,
        isolated: Map<String, StoredCredential> = emptyMap(),
    ): PresentationKeys {
        val policy = holderDidPolicy
        val resolver = CredentialPresentationKeyResolver { id, credential ->
            val stored = isolated[id] ?: findCredential(id)
            val bound = stored?.holderKeyBinding != null
            val needsDid = policy is HolderDidPolicy.OptIn && needsHolderDid(credential.format)
            val material = when {
                bound || WalletPresentationFormatRegistry.resolve(credential.format) == WalletPresentationFormatRegistry.SupportedFormat.MSO_MDOC ->
                    (stored?.let { resolveHolderKey(it, setOf(KeyUsage.SIGN)) }
                        ?: resolveHolderKey(id, setOf(KeyUsage.SIGN))).keyMaterial
                needsDid -> defaultKey
                else -> return@CredentialPresentationKeyResolver null
            }
            val did = if (needsDid) {
                val subject = credential.subject?.takeIf { it.startsWith("did:") }
                val selected = requireNotNull(requestedDid ?: policy.presentationDid(didStore, subject.takeIf { bound })) {
                    "This presentation requires a holder DID. Select one bound to the signing key."
                }
                val base = selected.substringBefore('#')
                require((subject == null || subject == base) && matchingDidMethod(selected, material) != null) {
                    "Select a holder DID matching the credential and its signing key"
                }
                base
            } else credential.subject
            val key = material.requireCrypto2SigningKey()
            CredentialPresentationKey(key, did, scaAuthorizer?.forKey(key))
        }
        if (policy !is HolderDidPolicy.OptIn) return PresentationKeys(requestedDid ?: defaultDid(), resolver)

        // Check every required DID before the first signature. Use those same keys for submission.
        try {
            val did = if (request.responseType == OpenID4VPResponseType.VP_TOKEN_ID_TOKEN) {
                SelfIssuedIdTokenBuilder.subjectDid(request, requestedDid ?: defaultDid(), preferThumbprint = true)?.let {
                    require(matchingDidMethod(it, defaultKey) != null) { "Select a holder DID matching the ID token signing key" }
                    it.substringBefore('#')
                }
            } else null
            val keys = mutableMapOf<String, CredentialPresentationKey>()
            for (match in matches.values.flatten()) {
                val raw = match.credential as RawDcqlCredential
                if (needsHolderDid(raw.format) && raw.id !in keys) {
                    keys[raw.id] = checkNotNull(resolver.resolve(raw.id, raw.originalCredential as DigitalCredential))
                }
            }
            return PresentationKeys(did, CredentialPresentationKeyResolver { id, credential ->
                keys[id] ?: resolver.resolve(id, credential)
            })
        } catch (e: IllegalArgumentException) {
            throw InvalidHolderSelection(e)
        }
    }

    private fun Wallet.mdocHolderKeyResolver(): suspend (String, DigitalCredential) -> Crypto2Key = { credentialId, _ ->
        resolveHolderKey(credentialId, setOf(KeyUsage.SIGN)).keyMaterial.requireCrypto2SigningKey()
    }

    suspend fun submitDcApiPresentation(
        wallet: Wallet,
        request: SubmitDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
    ): DcApiCredentialResponse = submitDcApiPresentation(
        wallet = wallet,
        request = request,
        onEvent = onEvent,
        transactionDataTypeRegistry = transactionDataTypeRegistry,
        scaAuthorizer = null,
    )

    suspend fun submitDcApiPresentation(
        wallet: Wallet,
        request: SubmitDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        scaAuthorizer: WalletScaPresentationAuthorizer?,
        paymentConsentPolicy: PaymentConsentPolicy? = null,
    ): DcApiCredentialResponse {
        request.selectedCredentialOptions.requireValidPresentationCredentialSelection()
        return previewedDcApiRequests.usePreparedRetainingOnFailure(wallet.id, request.requestId) { previewedRequest ->
            require(request.selectedCredentialOptions.all { it.credentialId in previewedRequest.allowedCredentialIds }) {
                "A selected credential was not offered by the retained Digital Credentials preview"
            }
            val resolvedRequest = previewedRequest.request
            val authorizationRequest = resolvedRequest.authorizationRequest
            // The Digital Credentials API is a crypto2-only surface: it ships no v1 key path, so a
            // wallet whose key material has no crypto2 representation cannot present through it.
            val keyMaterial = wallet.resolveKeyMaterial(null, setOf(KeyUsage.SIGN))
                ?: throw WalletSigningKeyUnavailableException("No key available: wallet has no keyStores and no staticKey")
            val holderKey = requireNotNull(keyMaterial.crypto2Key) {
                "Key '${keyMaterial.keyId}' has no crypto2 signing representation"
            }
            val selectedQueryIds = request.selectedCredentialOptions.mapTo(mutableSetOf()) { it.queryId }
            validateSelectedTransactionDataCredentials(
                authorizationRequest.transactionData.orEmpty(),
                selectedQueryIds,
            )
            onEvent(WalletSessionEvent.presentation_request_parsed)

            val selected = selectReviewedCredentials(wallet, requireNotNull(authorizationRequest.dcqlQuery),
                request.selectedCredentialOptions, request.selectedDisclosureOptions)
            paymentConsentPolicy?.let { policy ->
                previewedRequest.paymentConsent.confirm(request.paymentConsentRevision, authorizationRequest,
                    selected.matches, request.selectedCredentialOptions, request.selectedDisclosureOptions, keyMaterial, policy,
                    holderDid = request.did ?: wallet.defaultDid())
            }
            val selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>> = {
                onEvent(WalletSessionEvent.presentation_credentials_selected)
                selected.matches
            }

            val holders = wallet.presentationKeys(keyMaterial, request.did, authorizationRequest, selected.matches, scaAuthorizer)
            WalletPresentFunctionality2.walletPresentDcApiHandling(
                holderKey = holderKey,
                holderDid = holders.did,
                request = resolvedRequest,
                selectCredentialsForQuery = selectCredentialsForQuery,
                transactionDataTypeRegistry = transactionDataTypeRegistry,
                scaAuthorizer = scaAuthorizer?.let { authorizer ->
                    authorizer.forKey(holderKey)
                },
                credentialHolderKeyResolver = holders.credentials,
            ).getOrElse { error ->
                onEvent(WalletSessionEvent.presentation_failed)
                throw error
            }.also {
                onEvent(WalletSessionEvent.presentation_completed)
            }
        }
    }

    // ---------------------------------------------------------------------------
    // Isolated step handlers
    // ---------------------------------------------------------------------------

    /**
     * Lightweight resolver for the legacy isolated server endpoint.
     *
     * This returns only request metadata for callers that still drive the older
     * resolve -> match -> present flow. New presentation flows should use
     * [previewPresentation], which performs full request-object resolution and
     * verifier validation through [AuthorizationRequestResolver].
     */
    suspend fun resolveRequestWithTrust(
        wallet: Wallet,
        request: ResolveVpRequestRequest,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    ): ResolveVpRequestResult {
        val keyMaterial = wallet.resolveKeyMaterial(null, setOf(KeyUsage.SIGN))
            ?: throw WalletSigningKeyUnavailableException("No key available: wallet has no keyStores and no staticKey")
        val authRequest = WalletPresentFunctionality2.resolveAuthorizationRequest(
            presentationRequestUrl = request.requestUrl,
            unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
            legacyFallbackCallback = null,
            clientIdTrustConfiguration = clientIdTrustConfiguration,
            expectedRequestObjectAudience = expectedRequestObjectAudience,
            requestUriPostWalletMetadata = AuthorizationRequestResolver.buildRequestUriPostWalletMetadata(
                vpFormatsSupported = WalletPresentationFormatRegistry.buildVpFormatsSupported(
                    keyMaterial.presentationCapabilities(),
                ),
                trustConfiguration = clientIdTrustConfiguration,
                unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
            ),
        )

        return ResolveVpRequestResult(
            authorizationRequest = authRequest,
            nonce = authRequest.nonce,
            clientId = authRequest.clientId,
            responseUri = authRequest.responseUri?.let { Url(it) },
            hasRequestUri = request.requestUrl.parameters.contains("request_uri"),
            dcqlQuery = authRequest.dcqlQuery,
        )
    }

    /**
     * Runs DCQL matching against the supplied credentials without presenting.
     * Returns which credentials match which query IDs, so the caller can show
     * the user what will be shared before asking for consent.
     */
    suspend fun matchCredentials(request: MatchCredentialsRequest): MatchCredentialsResult {
        // Build index: rawCredential index → wallet credential id
        val idByIndex = request.credentials.withIndex().associate { (idx, stored) -> idx.toString() to stored.id }
        val candidates = request.credentials.mapIndexedNotNull { idx, stored ->
            stored.toDcqlCandidate(idx.toString(), request.dcqlQuery)
        }
        val matched = DcqlMatcher.findMatches(request.dcqlQuery, candidates.map { it.credential }, candidates.matchingContext()).getOrThrow()
        return buildMatchResult(matched, idByIndex)
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    // resolveKey is now wallet.resolveKey(keyId = keyId) - see Wallet.resolveKey

    /**
     * Builds a [MatchCredentialsResult] from raw DCQL match results and an index-to-wallet-id map.
     * Extracted to eliminate duplication between [matchCredentials] and [matchCredentialsFromStore].
     */
    private fun buildMatchResult(
        matched: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        idByIndex: Map<String, String>
    ) = MatchCredentialsResult(
        matchedQueryIds = matched.keys.toList(),
        matchCount = matched.values.sumOf { it.size },
        matchedCredentialIds = matched.mapValues { (_, results) ->
            results.map { idByIndex[it.credential.id] ?: it.credential.id }
        }
    )

    /**
     * DCQL-matches the wallet's own stored credentials against [query] without
     * presenting anything. Used to preview what credentials and fields would be
     * shared before asking the user for consent.
     *
     * Unlike [matchCredentials], the caller does not need to supply credentials
     * inline — they are streamed from [Wallet.credentialStores].
     */
    suspend fun matchCredentialsFromStore(
        wallet: Wallet,
        request: MatchCredentialsFromStoreRequest
    ): MatchCredentialsResult {
        val storedById = wallet.streamAllCredentials().toList().associateBy { it.id }
        if (storedById.isEmpty()) return MatchCredentialsResult(emptyList(), 0, emptyMap())

        val holderKeyEligibility = selectHolderKeyEligibleFromSnapshot(
            wallet = wallet,
            query = request.dcqlQuery,
            storedById = storedById,
        )
        val matched = holderKeyEligibility.matched
        val availableCredentialQueryIds = matched.filterValues { it.isNotEmpty() }.keys
        val requirements = request.dcqlQuery.requiredCredentialRequirements()
        if (!requirements.satisfiedBy(availableCredentialQueryIds)) {
            holderKeyEligibility.bindingFailureForUnsatisfiedRequirements(
                requirements = requirements,
                availableCredentialQueryIds = availableCredentialQueryIds,
            )?.let { throw it }
        }
        return buildMatchResult(matched, emptyMap())
    }

    /**
     * Builds a VP token after re-resolving and revalidating [BuildVpTokenRequest.requestUrl].
     *
     * Sensitive request fields (DCQL, nonce, transaction data) come from the freshly
     * resolved [AuthorizationRequest], never from a client-echoed copy.
     *
     * After a [previewPresentationStateless] Ready result, pass that result's `keyId` as
     * [BuildVpTokenRequest.keyId] so build validates and signs with the same key used during
     * preview. Build still re-validates against its effective signing key.
     *
     * Prefer [BuildVpTokenRequest.selectedCredentialOptions] (and optional
     * [BuildVpTokenRequest.selectedDisclosureOptions]) for the consent UI path.
     * [BuildVpTokenRequest.selectedCredentialIds] remains supported for the legacy
     * resolve → match → build flow.
     */
    suspend fun buildVpToken(
        wallet: Wallet,
        request: BuildVpTokenRequest,
        transactionDataTypeRegistry: TransactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolveAuthorizationRequest: suspend (Url) -> ResolvedAuthorizationRequest = { requestUrl ->
            this@WalletPresentationHandler.resolveAuthorizationRequest(
                { WalletPresentationFormatRegistry.defaultCapabilities() },
                requestUrl,
                clientIdTrustConfiguration,
                expectedRequestObjectAudience,
                unsignedRequestObjectPolicy,
            )
        },
    ): BuildVpTokenResult = buildVpToken(
        wallet, request, scaAuthorizer = null, transactionDataTypeRegistry,
        clientIdTrustConfiguration, expectedRequestObjectAudience, unsignedRequestObjectPolicy,
        resolveAuthorizationRequest,
    )

    /** Builds an isolated proof using trusted, application-owned SCA authorization. */
    suspend fun buildVpToken(
        wallet: Wallet,
        request: BuildVpTokenRequest,
        scaAuthorizer: WalletScaPresentationAuthorizer?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolveAuthorizationRequest: suspend (Url) -> ResolvedAuthorizationRequest = { requestUrl ->
            this@WalletPresentationHandler.resolveAuthorizationRequest(
                { WalletPresentationFormatRegistry.defaultCapabilities() },
                requestUrl,
                clientIdTrustConfiguration,
                expectedRequestObjectAudience,
                unsignedRequestObjectPolicy,
            )
        },
    ): BuildVpTokenResult = buildVpToken(
        wallet, request, scaAuthorizer, holderPoliciesToRun = null, transactionDataTypeRegistry,
        clientIdTrustConfiguration, expectedRequestObjectAudience, unsignedRequestObjectPolicy,
        resolveAuthorizationRequest,
    )

    /** When supplied, [holderPoliciesToRun] must allow the selected credentials before signing. */
    suspend fun buildVpToken(
        wallet: Wallet,
        request: BuildVpTokenRequest,
        scaAuthorizer: WalletScaPresentationAuthorizer?,
        holderPoliciesToRun: Flow<HolderPolicy>?,
        transactionDataTypeRegistry: TransactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolveAuthorizationRequest: suspend (Url) -> ResolvedAuthorizationRequest = { requestUrl ->
            this@WalletPresentationHandler.resolveAuthorizationRequest(
                { WalletPresentationFormatRegistry.defaultCapabilities() },
                requestUrl,
                clientIdTrustConfiguration,
                expectedRequestObjectAudience,
                unsignedRequestObjectPolicy,
            )
        },
    ): BuildVpTokenResult {
        val keyMaterial = request.key?.key?.let { WalletKeyStoreEntry(it.getKeyId(), it, null) }
            ?: wallet.resolveKeyMaterial(request.keyId, setOf(KeyUsage.SIGN))
            ?: throw IllegalArgumentException("Wallet has no key available for VP token building")
        val (resolvedAuthorizationRequest, validatedTransactionData) = resolveAndValidatePresentationRequest(
            requestUrl = request.requestUrl,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            formatCapabilities = { keyMaterial.presentationCapabilities() },
            resolveAuthorizationRequest = resolveAuthorizationRequest,
        )
        val authorizationRequest = resolvedAuthorizationRequest.authorizationRequest

        val dcqlQuery = authorizationRequest.dcqlQuery
            ?: throw IllegalArgumentException("AuthorizationRequest has no dcql_query")

        val selectedCredentialOptions = request.resolveSelectedCredentialOptions()
        selectedCredentialOptions.requireValidPresentationCredentialSelection()
        val selectedQueryIds = selectedCredentialOptions.mapTo(mutableSetOf()) { it.queryId }
        val requirements = dcqlQuery.requiredCredentialRequirements()
        require(requirements.satisfiedBy(selectedQueryIds)) {
            "Selected credential option(s) do not satisfy required presentation credential query constraints"
        }
        validateSelectedTransactionDataCredentials(
            authorizationRequest.transactionData.orEmpty(),
            selectedQueryIds,
        )

        val matched = selectFromStores(
            wallet = wallet,
            query = dcqlQuery,
            useWalletCredentialIds = true,
            eligibleCredentialIds = selectedCredentialOptions.mapTo(mutableSetOf()) { it.credentialId },
        )
        val missingSelectedQueries = selectedCredentialOptions
            .filter { option ->
                matched[option.queryId].orEmpty().none { result -> result.credential.id == option.credentialId }
            }
            .map { it.queryId }
            .distinct()
        if (missingSelectedQueries.isNotEmpty()) {
            throw RequiredCredentialUnavailableException(
                missingSelectedQueries,
                "No matches found for required credential queries: $missingSelectedQueries",
            )
        }
        val selected = matched.selectCredentialOptions(
            selectedCredentialOptions = selectedCredentialOptions,
            selectedDisclosureOptions = request.selectedDisclosureOptions,
        )
        require(requirements.satisfiedBy(selected.keys)) {
            "Selected credential option(s) do not match required presentation credential query constraints"
        }

        if (holderPoliciesToRun != null) {
            WalletPresentFunctionality2.requireHolderPoliciesAllow(holderPoliciesToRun, selected, validatedTransactionData)
        }

        val holders = wallet.presentationKeys(keyMaterial, request.did, authorizationRequest, selected, scaAuthorizer)
        val crypto2Key = keyMaterial.crypto2Key
        val vpToken = if (crypto2Key != null) {
            WalletPresentFunctionality2.buildVpToken(
                authorizationRequest = authorizationRequest,
                matchedCredentials = selected,
                holderKey = crypto2Key,
                holderDid = holders.did,
                transactionDataTypeRegistry = transactionDataTypeRegistry,
                clientMetadata = resolvedAuthorizationRequest.effectiveClientMetadata,
                credentialHolderKeyResolver = holders.credentials,
                scaAuthorizer = scaAuthorizer?.forKey(crypto2Key),
            )
        } else {
            WalletPresentFunctionality2.buildVpToken(
                authorizationRequest = authorizationRequest,
                matchedCredentials = selected,
                holderKey = requireNotNull(keyMaterial.legacyKey) {
                    "Key '${keyMaterial.keyId}' has no usable signing representation"
                },
                holderDid = holders.did,
                transactionDataTypeRegistry = transactionDataTypeRegistry,
                holderCrypto2Key = null,
                clientMetadata = resolvedAuthorizationRequest.effectiveClientMetadata,
                credentialHolderKeyResolver = holders.credentials,
                scaAuthorizer = null,
            )
        }
        val idToken = if (crypto2Key != null) {
            WalletPresentFunctionality2.buildIdToken(authorizationRequest, crypto2Key, holders.did)
        } else {
            WalletPresentFunctionality2.buildIdToken(
                authorizationRequest,
                requireNotNull(keyMaterial.legacyKey),
                holders.did,
            )
        }
        return BuildVpTokenResult(vpToken = vpToken, idToken = idToken)
    }

    /**
     * Isolated step 4: send the authorization response to the verifier.
     *
     * Re-resolves and revalidates [SendAuthorizationResponseRequest.requestUrl] so
     * `response_uri` / `response_mode` / encryption parameters are never taken from a
     * client-echoed [AuthorizationRequest].
     */
    suspend fun sendAuthorizationResponse(
        wallet: Wallet,
        request: SendAuthorizationResponseRequest,
        transactionDataTypeRegistry: TransactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        resolveAuthorizationRequest: suspend (Url) -> ResolvedAuthorizationRequest = { requestUrl ->
            this@WalletPresentationHandler.resolveAuthorizationRequest(
                { WalletPresentationFormatRegistry.defaultCapabilities() },
                requestUrl,
                clientIdTrustConfiguration,
                expectedRequestObjectAudience,
                unsignedRequestObjectPolicy,
            )
        },
    ): WalletPresentResult {
        val resolvedAuthorizationRequest = resolveAndValidatePresentationRequest(
            requestUrl = request.requestUrl,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            resolveAuthorizationRequest = resolveAuthorizationRequest,
        ).resolved
        return WalletPresentFunctionality2.sendAuthorizationResponse(
            authorizationRequest = resolvedAuthorizationRequest.authorizationRequest,
            vpToken = request.vpToken,
            idToken = request.idToken,
            clientMetadata = resolvedAuthorizationRequest.effectiveClientMetadata,
        ).getOrThrow()
    }

    /**
     * Streams credentials from wallet credential stores, converts each to a
     * [RawDcqlCredential], then runs DCQL matching — mirrors the Enterprise
     * WalletPresentFunctionality.selectCredentialsForQuery exactly.
     *
     * When [eligibleCredentialIds] is non-null, only those stored credentials are
     * candidates. Digital Credentials API preview and submit use this so a
     * `multiple=false` query rematches the OS-selected credential instead of
     * collapsing to the first store match.
     */
    internal suspend fun selectFromStores(
        wallet: Wallet,
        query: DcqlQuery,
        useWalletCredentialIds: Boolean = false,
        eligibleCredentialIds: Set<String>? = null,
        metadataHttpClient: HttpClient? = null,
    ): Map<String, List<DcqlMatcher.DcqlMatchResult>> = selectFromSnapshot(
        wallet = wallet,
        query = query,
        storedCredentials = wallet.presentationCredentials(eligibleCredentialIds),
        useWalletCredentialIds = useWalletCredentialIds,
        metadataHttpClient = metadataHttpClient,
    ).matches

    /**
     * Selects credentials for automatic presentation after excluding stored mdocs that cannot
     * resolve their certified holder key. Eligibility is evaluated before a query that disallows
     * multiple credentials chooses its single result, so an unusable earlier match cannot hide a
     * later presentable credential.
     */
    internal suspend fun selectPresentableFromStores(
        wallet: Wallet,
        query: DcqlQuery,
    ): Map<String, List<DcqlMatcher.DcqlMatchResult>> {
        val storedById = wallet.streamAllCredentials().toList().associateBy { it.id }
        val eligibility = selectHolderKeyEligibleFromSnapshot(
            wallet = wallet,
            query = query,
            storedById = storedById,
        )
        val availableQueryIds = eligibility.matched.filterValues { it.isNotEmpty() }.keys
        val requirements = query.requiredCredentialRequirements()
        if (!requirements.satisfiedBy(availableQueryIds)) {
            eligibility.bindingFailureForUnsatisfiedRequirements(
                requirements,
                availableQueryIds,
            )?.let { throw it }
        }
        return eligibility.matched
    }

    /**
     * Matches one immutable credential-store snapshot so eligibility checks and consent options are
     * derived from the same stored records instead of independently re-reading mutable stores.
     */
    private suspend fun selectFromSnapshot(
        wallet: Wallet,
        query: DcqlQuery,
        storedCredentials: List<StoredCredential>,
        useWalletCredentialIds: Boolean,
        metadataHttpClient: HttpClient? = null,
    ): CredentialSelection {
        if (wallet.credentialStores.isEmpty()) {
            throw ClientRequestException("Wallet has no credential stores — use presentCredentialIsolated to present inline credentials")
        }

        val resolvedCandidates = storedCredentials.mapIndexedNotNull { idx, stored ->
            stored.toDcqlCandidate(
                id = if (useWalletCredentialIds) stored.id else idx.toString(),
                query = query,
                metadataHttpClient = metadataHttpClient,
            )
        }

        val matched = DcqlMatcher.findMatches(query, resolvedCandidates.map { it.credential }, resolvedCandidates.matchingContext()).getOrThrow()
        return CredentialSelection(matched, resolvedCandidates.mapNotNull { candidate ->
            candidate.metadata?.snapshot()?.let { candidate.credential.id to it }
        }.toMap())
    }

    private suspend fun selectHolderKeyEligibleFromSnapshot(
        wallet: Wallet,
        query: DcqlQuery,
        storedById: Map<String, StoredCredential>,
    ): HolderKeyEligibleMatches {
        val originalQueries = query.credentials.associateBy { it.id }
        val candidateQuery = query.copy(
            credentials = query.credentials.map { it.copy(multiple = true) },
        )
        val structuralMatches = selectFromSnapshot(
            wallet = wallet,
            query = candidateQuery,
            storedCredentials = storedById.values.toList(),
            useWalletCredentialIds = true,
        ).matches.mapValues { (queryId, results) ->
            val originalQuery = originalQueries.getValue(queryId)
            results.map { it.copy(originalQuery = originalQuery) }
        }
        val eligibility = wallet.holderKeyEligibleMatches(
            matched = structuralMatches,
            storedById = storedById,
        )
        return eligibility.copy(
            matched = eligibility.matched.mapValues { (queryId, results) ->
                if (originalQueries.getValue(queryId).multiple) results else results.take(1)
            },
        )
    }

    private data class HolderKeyEligibleMatches(
        val matched: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        val bindingFailuresByQueryId: Map<String, List<HolderKeyBindingException>>,
    ) {
        fun bindingFailureForUnavailablePresentation(
            transactionDataCredentialIdGroups: List<List<String>>,
            requirements: List<PresentationCredentialRequirement>,
            availableCredentialQueryIds: Set<String>,
        ): HolderKeyBindingException? {
            val hasUnavailableTransactionData = transactionDataCredentialIdGroups.any { credentialIds ->
                credentialIds.none(availableCredentialQueryIds::contains)
            }
            return if (hasUnavailableTransactionData) {
                bindingFailureForUnavailableTransactionData(
                    credentialIdGroups = transactionDataCredentialIdGroups,
                    availableCredentialQueryIds = availableCredentialQueryIds,
                )
            } else {
                bindingFailureForUnsatisfiedRequirements(requirements, availableCredentialQueryIds)
            }
        }

        fun bindingFailureForUnsatisfiedRequirements(
            requirements: List<PresentationCredentialRequirement>,
            availableCredentialQueryIds: Set<String>,
        ): HolderKeyBindingException? = requirements.asSequence()
            .filterNot { listOf(it).satisfiedBy(availableCredentialQueryIds) }
            .flatMap { requirement ->
                requirement.options.asSequence().filter { option ->
                    option.isNotEmpty() &&
                        option.any { it !in availableCredentialQueryIds } &&
                        option.all { queryId ->
                            queryId in availableCredentialQueryIds ||
                                bindingFailuresByQueryId[queryId].orEmpty().isNotEmpty()
                        }
                }
            }
            .flatMap { option ->
                option.asSequence().flatMap { bindingFailuresByQueryId[it].orEmpty().asSequence() }
            }
            .firstOrNull()

        fun bindingFailureForUnavailableTransactionData(
            credentialIdGroups: List<List<String>>,
            availableCredentialQueryIds: Set<String>,
        ): HolderKeyBindingException? = credentialIdGroups
            .firstOrNull { credentialIds -> credentialIds.none(availableCredentialQueryIds::contains) }
            ?.asSequence()
            ?.flatMap { bindingFailuresByQueryId[it].orEmpty().asSequence() }
            ?.firstOrNull()

        fun firstBindingFailure(): HolderKeyBindingException? =
            bindingFailuresByQueryId.values.asSequence().flatten().firstOrNull()
    }

    /**
     * Removes structurally matching mdocs whose certified DeviceKey cannot be resolved to one current
     * Crypto2 signing key while retaining per-query failures until DCQL requirements are evaluated.
     */
    private suspend fun Wallet.holderKeyEligibleMatches(
        matched: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        storedById: Map<String, StoredCredential>,
    ): HolderKeyEligibleMatches {
        val bindingFailuresByQueryId = mutableMapOf<String, MutableList<HolderKeyBindingException>>()
        val eligible = matched.mapValues { (queryId, results) ->
            results.filter { result ->
                val raw = result.credential as RawDcqlCredential
                val stored = storedById[raw.id]
                    ?: throw ClientStateConflictException("Credential '${raw.id}' disappeared while checking holder-key eligibility")
                if (stored.credential !is id.walt.credentials.formats.MdocsCredential) {
                    true
                } else {
                    try {
                        resolveHolderKey(stored, setOf(KeyUsage.SIGN))
                        true
                    } catch (failure: HolderKeyBindingException) {
                        bindingFailuresByQueryId.getOrPut(queryId, ::mutableListOf) += failure
                        false
                    }
                }
            }
        }
        return HolderKeyEligibleMatches(eligible, bindingFailuresByQueryId)
    }

    internal fun DcqlQuery.requiredCredentialRequirements(): List<PresentationCredentialRequirement> =
        credentialSets
            ?.takeIf { it.isNotEmpty() }
            ?.let { sets ->
                sets.filter { it.required }
                    .map { PresentationCredentialRequirement(options = it.options) }
            }
            ?: listOf(PresentationCredentialRequirement(options = listOf(credentials.map { it.id })))

    internal fun List<PresentationCredentialRequirement>.satisfiedBy(selectedQueryIds: Set<String>): Boolean =
        all { requirement ->
            requirement.options.any { option ->
                option.isNotEmpty() && option.all { queryId -> queryId in selectedQueryIds }
            }
        }

    internal fun List<PresentationCredentialSelection>.requireValidPresentationCredentialSelection() {
        require(isNotEmpty()) {
            "At least one credential option must be selected for presentation"
        }
        require(all { it.queryId.isNotBlank() && it.credentialId.isNotBlank() }) {
            "Selected presentation credential options must include non-blank query and credential IDs"
        }
        val duplicateSelection = groupingBy { it }
            .eachCount()
            .entries
            .firstOrNull { (_, count) -> count > 1 }
            ?.key
        require(duplicateSelection == null) {
            "Selected presentation credential options must not contain duplicate query and credential IDs"
        }
    }

    internal fun List<PresentationDisclosureSelection>.requireValidPresentationDisclosureSelection() {
        require(all { it.queryId.isNotBlank() && it.credentialId.isNotBlank() && it.path.isNotBlank() }) {
            "Selected presentation disclosure options must include non-blank query IDs, credential IDs, and paths"
        }
    }

    internal fun Map<String, List<DcqlMatcher.DcqlMatchResult>>.selectCredentialOptions(
        selectedCredentialOptions: List<PresentationCredentialSelection>,
        selectedDisclosureOptions: List<PresentationDisclosureSelection>? = null,
    ): Map<String, List<DcqlMatcher.DcqlMatchResult>> {
        selectedCredentialOptions.requireValidPresentationCredentialSelection()
        selectedDisclosureOptions?.requireValidPresentationDisclosureSelection()
        val selectedOptions = selectedCredentialOptions.toSet()
        val availableOptions = flatMap { (queryId, results) ->
            results.map { result -> result.toPresentationCredentialSelection(queryId) }
        }.toSet()

        val unknownSelection = selectedOptions.firstOrNull { selection -> selection !in availableOptions }
        require(unknownSelection == null) {
            "Selected credential option does not match the presentation preview"
        }

        val multipleAllowedByQueryId = mapValues { (_, results) ->
            results.firstOrNull()?.originalQuery?.multiple == true
        }
        val invalidMultipleSelection = selectedOptions
            .groupBy { selection -> selection.queryId }
            .entries
            .firstOrNull { (queryId, selections) ->
                selections.size > 1 && multipleAllowedByQueryId[queryId] != true
            }
        require(invalidMultipleSelection == null) {
            "Selected credential options must not contain multiple credentials for a non-multiple presentation query"
        }

        val selectedDisclosurePathsByOption = selectedDisclosureOptions
            ?.groupBy(
                keySelector = { selection ->
                    PresentationCredentialSelection(
                        queryId = selection.queryId,
                        credentialId = selection.credentialId,
                    )
                },
                valueTransform = { selection -> selection.path },
            )
            ?.mapValues { (_, paths) -> paths.toSet() }
        val unselectedDisclosureOption = selectedDisclosurePathsByOption
            ?.keys
            ?.firstOrNull { selection -> selection !in selectedOptions }
        require(unselectedDisclosureOption == null) {
            "Selected disclosure option does not match a selected credential option"
        }

        return mapValues { (queryId, results) ->
            results.filter { result ->
                result.toPresentationCredentialSelection(queryId) in selectedOptions
            }.map { result ->
                if (selectedDisclosurePathsByOption == null) {
                    result
                } else {
                    val option = result.toPresentationCredentialSelection(queryId)
                    result.selectDisclosures(
                        selectedPaths = selectedDisclosurePathsByOption[option].orEmpty(),
                    )
                }
            }
        }.filterValues { it.isNotEmpty() }
            .also { selected ->
                require(selected.isNotEmpty()) {
                    "At least one selected credential option must match the presentation request"
                }
            }
    }

    private fun DcqlMatcher.DcqlMatchResult.selectDisclosures(
        selectedPaths: Set<String>,
    ): DcqlMatcher.DcqlMatchResult {
        val plan = originalQuery.claimSelectionPlan()
        val claims = availablePresentationClaims(plan) ?: run {
            require(selectedPaths.isEmpty()) {
                "Selected disclosure option does not match the presentation preview"
            }
            return this
        }
        val selectivelyDisclosablePaths = claims
            .filterValues { claim -> claim.selectivelyDisclosable }
            .keys
        val unknownPaths = selectedPaths - selectivelyDisclosablePaths
        require(unknownPaths.isEmpty()) {
            "Selected disclosure option does not match a selectively disclosable presentation claim"
        }
        val retainedPaths = plan.requiredPaths + selectedPaths
        val retainedClaimPaths = retainedPaths + claims
            .filterValues { claim -> !claim.selectivelyDisclosable }
            .keys
        require(plan.satisfiedBy(retainedClaimPaths)) {
            "Selected disclosure option(s) do not satisfy required presentation claim constraints"
        }

        val retainedClaims = claims.filter { (path, claim) -> !claim.selectivelyDisclosable || path in retainedPaths }
        return copy(
            selectedDisclosures = retainedClaims.mapValues { (_, claim) -> claim.value },
            disclosuresByPath = retainedClaims.mapValues { (_, claim) -> claim.disclosures },
        )
    }

    private fun DcqlMatcher.DcqlMatchResult.toPresentationCredentialSelection(queryId: String) =
        PresentationCredentialSelection(
            queryId = queryId,
            credentialId = credential.id,
        )

    /**
     * @param capabilities resolved lazily: wallet metadata is only advertised when a `request_uri` is
     *   actually fetched, so a request carrying its object inline needs no signing key to be resolved.
     */
    private suspend fun resolveAuthorizationRequest(
        capabilities: () -> WalletPresentationFormatRegistry.RuntimeCapabilities,
        requestUrl: Url,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    ): ResolvedAuthorizationRequest {
        val haipRedirect = requestUrl.protocol.name.equals("haip-vp", ignoreCase = true)
        val requestPolicy = if (haipRedirect) {
            require(!requestUrl.parameters["request_uri"].isNullOrBlank()) {
                "haip-vp requires a signed Request Object by reference (request_uri)"
            }
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED
        } else unsignedRequestObjectPolicy
        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = requestUrl,
            unsignedRequestObjectPolicy = requestPolicy,
            trustConfiguration = clientIdTrustConfiguration,
            expectedRequestObjectAudience = expectedRequestObjectAudience,
            fetchRequestUri = { requestUri, requestUriMethod ->
                WebDataFetcher(WebDataFetcherId.OPENID4VP_WALLET_RESOLVE_AUTHORIZATIONREQUEST).use { fetcher ->
                    AuthorizationRequestResolver.fetchRequestUriWithWebDataFetcher(
                        webResolveAuthReq = fetcher,
                        requestUri = requestUri,
                        unsignedRequestObjectPolicy = requestPolicy,
                        requestUriMethod = requestUriMethod,
                        expectedRequestObjectAudience = expectedRequestObjectAudience,
                        requestUriPostWalletMetadata = AuthorizationRequestResolver.buildRequestUriPostWalletMetadata(
                            WalletPresentationFormatRegistry.buildVpFormatsSupported(capabilities()),
                            clientIdTrustConfiguration,
                            requestPolicy,
                        ),
                    )
                }
            },
        )
        if (haipRedirect) {
            require(resolved.authorizationRequest.responseMode == OpenID4VPResponseMode.DIRECT_POST_JWT) {
                "haip-vp requires encrypted direct_post.jwt responses"
            }
        }
        return resolved
    }

    /**
     * Re-resolves [requestUrl] and runs [PresentationRequestValidator], failing closed when
     * the request is invalid. Used by HTTP continuation steps that must not trust a
     * client-echoed [AuthorizationRequest].
     *
     * Key-independent request checks always run. Pass [formatCapabilities] derived from the
     * effective signing key when the caller will sign; omit it for non-signing steps such as
     * [sendAuthorizationResponse].
     */
    private suspend fun resolveAndValidatePresentationRequest(
        requestUrl: Url,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        formatCapabilities: (() -> WalletPresentationFormatRegistry.RuntimeCapabilities)? = null,
        resolveAuthorizationRequest: suspend (Url) -> ResolvedAuthorizationRequest,
    ): ValidatedPresentationRequest {
        val resolvedAuthorizationRequest = resolveAuthorizationRequest(requestUrl)
        val validation = PresentationRequestValidator.validate(
            resolvedRequest = resolvedAuthorizationRequest,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            formatCapabilities = formatCapabilities,
        )
        if (validation is PresentationRequestValidationResult.Invalid) {
            if (validation.error.code == WalletPresentFunctionality2.OID4VPErrorCode.INVALID_TRANSACTION_DATA) {
                throw InvalidPresentationTransactionDataException(validation.error.message)
            }
            throw ClientRequestException(
                "Presentation request is invalid (${validation.error.code.code}): ${validation.error.message}"
            )
        }
        return ValidatedPresentationRequest(
            resolvedAuthorizationRequest,
            (validation as PresentationRequestValidationResult.Valid).transactionData,
        )
    }

    private data class ValidatedPresentationRequest(
        val resolved: ResolvedAuthorizationRequest,
        val transactionData: List<DecodedTransactionData>,
    )

    internal suspend fun rememberPreviewedAuthorizationRequest(
        wallet: Wallet,
        preview: PreviewedPresentation,
    ): PresentationPreviewHandle = PresentationPreviewHandle(
        previewedAuthorizationRequests.create(
            walletId = wallet.id,
            value = preview,
        )
    )

    internal suspend fun consumePreviewedAuthorizationRequest(
        wallet: Wallet,
        handle: PresentationPreviewHandle,
        validate: (PreviewedPresentation) -> Unit = {},
    ): PreviewedPresentation = previewedAuthorizationRequests.consume(
        walletId = wallet.id,
        id = handle.value,
        validate = validate,
    )

    /** Explicitly discards a reviewed presentation without contacting the verifier. */
    suspend fun discardPreview(wallet: Wallet, handle: PresentationPreviewHandle) {
        previewedAuthorizationRequests.discard(walletId = wallet.id, id = handle.value)
    }

    /** Discards only a preview issued by this exact open wallet instance. */
    suspend fun discardInstancePreview(wallet: Wallet, handle: PresentationPreviewHandle) {
        previewedAuthorizationRequests.discard(wallet.id, handle.value) { require(it.owner === wallet) { "Preview belongs to another wallet instance" } }
    }

    /** Releases the previews belonging to one closing wallet instance. */
    suspend fun closeInstancePreviews(wallet: Wallet) {
        previewedAuthorizationRequests.clearInstance(wallet.id) { it.owner === wallet }
        previewedDcApiRequests.clearInstance(wallet.id) { it.owner === wallet }
    }

    suspend fun clearPreviews(wallet: Wallet) {
        previewedAuthorizationRequests.clearWallet(wallet.id)
        previewedDcApiRequests.clearWallet(wallet.id)
    }

    private suspend fun rememberPreviewedDcApiRequest(
        wallet: Wallet,
        request: ResolvedDcApiRequest,
        allowedCredentialIds: Set<String>,
    ): String = previewedDcApiRequests.create(wallet.id, PreviewedDcApiRequest(wallet, request, allowedCredentialIds))

    internal fun DcqlMatcher.DcqlMatchResult.toPresentationDisclosures(): List<PresentationDisclosure> {
        val plan = originalQuery.claimSelectionPlan()
        val claims = availablePresentationClaims(plan).orEmpty()
        // Disclosures presented whatever the user selects; an optional claim needing only these cannot be withheld
        val requiredDisclosures = claims.filterKeys(plan::isRequired).values.flatMapTo(mutableSetOf()) { it.disclosures }
        val requested = claims.map { (path, claim) ->
            val required = plan.isRequired(path)
            val value = claim.value
            when {
                claim.selectivelyDisclosable -> {
                    val presentedAnyway = required || claim.disclosures.all { it in requiredDisclosures }
                    PresentationDisclosure(
                        path = path,
                        name = (value as? DcqlDisclosure)?.name ?: claimName(path) ?: path.substringAfterLast('.', path),
                        value = disclosedValue(path, claim),
                        selectivelyDisclosable = true,
                        required = presentedAnyway,
                        selectable = plan.isSelectable(path, claim) && !presentedAnyway,
                    )
                }
                // Clear text, but its own children may be disclosures that are not presented
                value is JsonElement -> PresentationDisclosure(
                    path = path,
                    name = claimName(path) ?: path.substringAfterLast('.', path),
                    value = disclosedValue(path, claim),
                    selectivelyDisclosable = false,
                    required = required,
                    selectable = false,
                )
                else -> PresentationDisclosure(
                    path = path,
                    name = path.substringAfterLast('.', path),
                    value = (value as? DcqlDisclosure)?.value ?: JsonPrimitive(value.toString()),
                    selectivelyDisclosable = false,
                    required = required,
                    selectable = false,
                )
            }
        }
        // Consent must include clear-text claims carried by the signed credential even when the
        // verifier did not ask for them. This is preview-only: selection and payload generation
        // remain owned by the matcher/presenter. An mdoc sends selected elements, not its full data.
        val included = alwaysIncludedPresentationClaims()
        return requested + included.filterNot { claim ->
            requested.any { it.path == claim.path || claim.path.startsWith("${it.path}.") }
        }
    }

    private fun DcqlMatcher.DcqlMatchResult.alwaysIncludedPresentationClaims(): List<PresentationDisclosure> {
        if (credential.format == "mso_mdoc") return emptyList()
        val original = (credential as? RawDcqlCredential)?.originalCredential as? DigitalCredential
        val selective = original as? SelectivelyDisclosableVerifiableCredential
        // Only the original signed payload proves which SD-JWT values are unconditionally visible.
        val payload = if (!credential.disclosures.isNullOrEmpty()) selective?.originalCredentialData
            ?: return emptyList() else selective?.originalCredentialData ?: credential.data
        val root = if (originalQuery.claims.orEmpty().any { it.path.firstOrNull() == JsonPrimitive("$") }) listOf("$") else emptyList()
        val claims = mutableListOf<PresentationDisclosure>()
        fun visible(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.filterKeys { it !in setOf("_sd", "_sd_alg", "...") }.mapValues { visible(it.value) })
            is JsonArray -> JsonArray(value.filterNot { it is JsonObject && "..." in it }.map(::visible))
            else -> value
        }
        fun collect(value: JsonElement, path: List<String>, name: String) {
            when (value) {
                is JsonObject -> value.forEach { (key, child) ->
                    if (key !in setOf("_sd", "_sd_alg", "...")) collect(child, path + key, key)
                }
                else -> claims += PresentationDisclosure((root + path).joinToString(".") { JsonPrimitive(it).toString() }, name, visible(value),
                    selectivelyDisclosable = false, required = false, selectable = false, requested = false)
            }
        }
        collect(payload, emptyList(), "")
        return claims
    }

    /**
     * The last claim name in the requested path, e.g. `nationalities` for `["nationalities", 1]`.
     * Array elements have no name of their own, so rows for them are labelled after their array.
     */
    private fun DcqlMatcher.DcqlMatchResult.claimName(path: String): String? =
        originalQuery.claims.orEmpty().firstOrNull { it.pathKey() == path }?.path
            ?.lastOrNull { segment -> segment is JsonPrimitive && segment.isString }
            ?.jsonPrimitive?.content

    /** A requested claim with the disclosures presenting it; none when it is visible without disclosures. */
    private class PresentationClaim(val value: Any, val disclosures: List<DcqlDisclosure>) {
        val selectivelyDisclosable: Boolean get() = disclosures.isNotEmpty()
    }

    private fun DcqlMatcher.DcqlMatchResult.availablePresentationClaims(
        plan: ClaimSelectionPlan,
    ): Map<String, PresentationClaim>? {
        val selected = selectedDisclosures ?: return null
        fun claim(path: String, value: Any) = PresentationClaim(value, disclosuresByPath[path] ?: listOfNotNull(value as? DcqlDisclosure))
        if (plan.optionalPaths.isEmpty()) return selected.mapValues { (path, value) -> claim(path, value) }

        val expanded = linkedMapOf<String, PresentationClaim>()
        val selectedByPath = selected.toMutableMap()
        originalQuery.claims.orEmpty().forEach { claim ->
            val path = claim.pathKey()
            val selectedValue = selectedByPath.remove(path)
            when {
                selectedValue != null -> expanded[path] = claim(path, selectedValue)
                path in plan.optionalPaths -> matchOptionalClaim(claim)?.let { expanded[path] = it }
            }
        }
        selectedByPath.forEach { (path, value) -> expanded[path] = claim(path, value) }
        return expanded
    }

    /** An optional claim outside the claim set the matcher chose, offered only if it can be withheld. */
    private fun DcqlMatcher.DcqlMatchResult.matchOptionalClaim(claim: ClaimsQuery): PresentationClaim? {
        DcqlMatcher.matchClaim(credential, claim).getOrNull()
            ?.takeIf { match -> match.disclosures.isNotEmpty() }
            ?.let { match -> return PresentationClaim(match.value ?: JsonArray(emptyList()), match.disclosures) }

        // Disclosures without a location can only be found by claim name
        val claimName = claim.path
            .lastOrNull { pathPart -> pathPart is JsonPrimitive && pathPart.isString }
            ?.jsonPrimitive?.content
            ?: return null
        val allowedValues = claim.values.orEmpty()
        return credential.disclosures?.firstOrNull { disclosure ->
            disclosure.location == null && disclosure.name == claimName &&
                (allowedValues.isEmpty() || disclosure.value in allowedValues)
        }?.let { PresentationClaim(it, listOf(it)) }
    }

    /**
     * What the verifier sees at [path] once [claim]'s disclosures are presented: claims and array elements
     * with a disclosure of their own that is not presented are left out, so consent matches the presentation.
     */
    private fun DcqlMatcher.DcqlMatchResult.disclosedValue(path: String, claim: PresentationClaim): JsonElement {
        val fallback = (claim.value as? DcqlDisclosure)?.value ?: claim.value as? JsonElement ?: JsonPrimitive(claim.value.toString())
        val claimPath = originalQuery.claims.orEmpty().firstOrNull { it.pathKey() == path }?.path ?: return fallback
        val presentedLocations = claim.disclosures.map { it.location ?: return fallback }.toSet()
        val withheldLocations = credential.disclosures.orEmpty().mapNotNull { it.location }.filterNot { it in presentedLocations }.toSet()

        fun isWithheld(location: List<JsonElement>) =
            withheldLocations.any { it.size <= location.size && it == location.subList(0, it.size) }

        // Only the selected claim's own subtree is walked; a leaf is returned as is
        fun withoutWithheld(element: JsonElement, location: List<JsonElement>): JsonElement = when (element) {
            is JsonObject -> JsonObject(element.mapNotNull { (key, value) ->
                val child = location + JsonPrimitive(key)
                if (child in withheldLocations) null else key to withoutWithheld(value, child)
            }.toMap())
            is JsonArray -> JsonArray(element.mapIndexedNotNull { index, value ->
                val child = location + JsonPrimitive(index)
                if (child in withheldLocations) null else withoutWithheld(value, child)
            })
            else -> element
        }

        val root = (credential.data["vc"] as? JsonObject) ?: credential.data
        val selectedValues = DcqlMatcher.processClaimsPath(root, claimPath).getOrElse { return fallback }
            .mapNotNull { (location, value) ->
                when {
                    withheldLocations.isEmpty() -> value
                    isWithheld(location) -> null
                    else -> withoutWithheld(value, location)
                }
            }
        return selectedValues.singleOrNull()?.takeIf { claimPath.lastOrNull() !is JsonNull } ?: JsonArray(selectedValues)
    }

    private data class ClaimSelectionPlan(
        val requiredPaths: Set<String>,
        val optionalPaths: Set<String>,
        private val allClaimPaths: Set<String>,
        private val claimSetOptions: List<Set<String>>?,
    ) {
        fun isRequired(path: String): Boolean = path in requiredPaths

        fun isSelectable(path: String, claim: PresentationClaim): Boolean = path in optionalPaths && claim.selectivelyDisclosable

        fun satisfiedBy(selectedPathKeys: Set<String>): Boolean =
            claimSetOptions
                ?.any { option -> option.isNotEmpty() && option.all { path -> path in selectedPathKeys } }
                ?: allClaimPaths.all { path -> path in selectedPathKeys }
    }

    private fun CredentialQuery.claimSelectionPlan(): ClaimSelectionPlan {
        val claims = claims.orEmpty()
        val allClaimPaths = claims.mapTo(linkedSetOf()) { it.pathKey() }
        val claimSets = claimSets
        if (claimSets.isNullOrEmpty()) {
            return ClaimSelectionPlan(
                requiredPaths = allClaimPaths,
                optionalPaths = emptySet(),
                allClaimPaths = allClaimPaths,
                claimSetOptions = null,
            )
        }

        val pathByClaimId = claims
            .mapNotNull { claim -> claim.id?.let { id -> id to claim.pathKey() } }
            .toMap()
        val requiredClaimIds = claimSets
            .map { ids -> ids.toSet() }
            .reduceOrNull { required, option -> required intersect option }
            .orEmpty()
        val claimIdsInAnySet = claimSets.flatten().toSet()

        return ClaimSelectionPlan(
            requiredPaths = requiredClaimIds.mapNotNullTo(linkedSetOf()) { id -> pathByClaimId[id] },
            optionalPaths = (claimIdsInAnySet - requiredClaimIds).mapNotNullTo(linkedSetOf()) { id -> pathByClaimId[id] },
            allClaimPaths = allClaimPaths,
            claimSetOptions = claimSets.mapNotNull { optionIds ->
                optionIds
                    .mapNotNullTo(linkedSetOf()) { id -> pathByClaimId[id] }
                    .takeIf { paths -> paths.size == optionIds.size }
            },
        )
    }

    private fun ClaimsQuery.pathKey(): String = path.joinToString(".")

    internal fun validateSelectedTransactionDataCredentials(
        transactionData: List<String>,
        selectedQueryIds: Set<String>,
    ) {
        decodeList(transactionData).forEach { decoded ->
            val selectedTransactionCredentialIds = decoded.transactionData.credentialIds
                .filter { it in selectedQueryIds }
            require(selectedTransactionCredentialIds.size == 1) {
                "transaction_data credential_ids must reference exactly one selected credential for transaction authorization"
            }
        }
    }

    private data class CredentialSelection(
        val matches: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        val typeMetadataSnapshots: Map<String, JsonObject>,
    )

    private data class CredentialCandidate(val credential: RawDcqlCredential, val metadata: ResolvedTypeMetadata?)

    private fun List<CredentialCandidate>.matchingContext() = DcqlMatchingContext(
        buildMap {
            for (candidate in this@matchingContext) {
                val types = candidate.metadata?.types ?: continue
                if (types.isNotEmpty()) put(candidate.credential, types)
            }
        },
    )

    /** An unusable stored credential cannot fail matching for the other candidates. */
    private suspend fun StoredCredential.toDcqlCandidate(
        id: String, query: DcqlQuery? = null, metadataHttpClient: HttpClient? = null,
    ): CredentialCandidate? {
        val credential = this.credential
        val sdvc = credential as? SelectivelyDisclosableVerifiableCredential
        val disclosures = try {
            sdvc?.locatedDisclosures()
        } catch (_: IllegalArgumentException) {
            log.warn { "Skipping a credential with invalid disclosures" }
            return null
        }
        val resolved = try {
            resolveTypeMetadata(httpClient = metadataHttpClient, fetchIfMissing = query?.credentials?.any { item ->
                val meta = item.meta as? SdJwtVcMeta
                meta != null && credential.credentialData["vct"]?.jsonPrimitive?.content !in meta.vctValues
            } == true)
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: IllegalArgumentException) {
            log.warn { "Skipping a credential with invalid type metadata" }
            return null
        }
        return CredentialCandidate(RawDcqlCredential(
            id = id,
            format = credential.format,
            data = credential.credentialData,
            originalCredential = credential,
            disclosures = disclosures?.map { DcqlDisclosure(it.name, it.value, it.location) }
        ), resolved)
    }
}

/**
 * Presentation capabilities of exactly this key material.
 *
 * Deliberately scoped to one key rather than to the union of every signing key in the wallet:
 * submission signs with a single key, so anything advertised to or accepted from a Verifier beyond
 * that key's capabilities could be accepted while previewing and then fail while signing.
 * Mirrors the capability computation in `WalletPresentFunctionality2.walletPresentHandlingWithKey`.
 */
/**
 * Defers the "a key is required" failure to the point where the key is actually used.
 *
 * The key is still selected once, before anything else, so every consumer sees the same key. But a
 * request that is rejected without ever needing a key - an untrusted client identifier, a malformed
 * request - must surface that rejection, not a wallet-local missing-key error.
 */
internal fun WalletKeyStoreEntry?.requiredOnUse(): () -> WalletKeyStoreEntry = {
    this ?: throw WalletSigningKeyUnavailableException("No key available: wallet has no keyStores and no staticKey")
}

private suspend fun resolvePreviewKeyMaterial(
    wallet: Wallet,
    request: PreviewPresentationRequest,
): WalletKeyStoreEntry? =
    request.key?.key?.let { WalletKeyStoreEntry(it.getKeyId(), it, null) }
        ?: wallet.resolveKeyMaterial(request.keyId, setOf(KeyUsage.SIGN))

internal fun WalletKeyStoreEntry.presentationCapabilities(): WalletPresentationFormatRegistry.RuntimeCapabilities =
    WalletPresentationFormatRegistry.capabilitiesFromKeys(
        keys = listOfNotNull(crypto2Key),
        fallbackKeyTypes = setOfNotNull(legacyKey?.keyType?.takeIf { crypto2Key == null }),
    )

/**
 * Request-level format checks see the wallet default key. mdoc device authentication uses the
 * key bound to each credential, so those COSE algorithms are added before
 * [PresentationRequestValidator] decides whether any requested format is possible.
 */
private suspend fun WalletPresentationFormatRegistry.RuntimeCapabilities.withBoundMdocDeviceAuthentication(
    stored: List<StoredCredential>,
    resolveMdocHolderKey: suspend (credentialId: String, credential: DigitalCredential) -> Crypto2Key,
): WalletPresentationFormatRegistry.RuntimeCapabilities {
    val boundMdocAlgorithms = stored.flatMap { storedCredential ->
        if (
            WalletPresentationFormatRegistry.resolve(storedCredential.credential.format) !=
            WalletPresentationFormatRegistry.SupportedFormat.MSO_MDOC
        ) {
            return@flatMap emptyList()
        }
        runCatching {
            WalletPresentationFormatRegistry.capabilitiesFromKeys(
                listOf(resolveMdocHolderKey(storedCredential.id, storedCredential.credential)),
            ).supportedMdocCoseAlgorithms
        }.getOrDefault(emptyList())
    }
    val mdocAlgorithms = (supportedMdocCoseAlgorithms + boundMdocAlgorithms).distinct().sorted()
    return copy(
        supportedFormats = if (mdocAlgorithms.isEmpty()) {
            supportedFormats
        } else {
            supportedFormats + WalletPresentationFormatRegistry.SupportedFormat.MSO_MDOC
        },
        supportedMdocCoseAlgorithms = mdocAlgorithms,
    )
}

private suspend fun List<PresentationCredentialOption>.compatibleWithVerifierFormats(
    verifierFormats: Map<String, JsonObject>?,
    capabilitiesFor: suspend (PresentationCredentialOption) -> WalletPresentationFormatRegistry.RuntimeCapabilities?,
): List<PresentationCredentialOption> = buildList {
    for (option in this@compatibleWithVerifierFormats) {
        val format = WalletPresentationFormatRegistry.resolve(option.format) ?: continue
        val capabilities = capabilitiesFor(option) ?: continue
        if (WalletPresentationFormatRegistry.supportsFormat(format, verifierFormats, capabilities)) {
            add(option)
        }
    }
}
// ---------------------------------------------------------------------------
// Isolated-step request / response types for the manual presentation flow
// ---------------------------------------------------------------------------

/**
 * Builds a VP token after re-resolving [requestUrl].
 *
 * [requestUrl] is re-resolved and revalidated server-side so DCQL / nonce / transaction
 * data are never taken from a client-echoed [AuthorizationRequest].
 *
 * Prefer [selectedCredentialOptions] (+ optional [selectedDisclosureOptions]) for consent UIs.
 * [selectedCredentialIds] remains for the legacy resolve → match → build path.
 *
 * After a stateless preview, pass the Ready `keyId` here so build uses the same signing key
 * that preview validated against.
 */
@Serializable
data class BuildVpTokenRequest(
    /**
     * Original OpenID4VP request URL from preview / resolve-request.
     * Re-resolved on every call; do not echo the preview [AuthorizationRequest].
     */
    override val requestUrl: Url,
    /**
     * User-selected credential options (queryId + credentialId), preferred for consent UIs.
     * When non-empty, takes precedence over [selectedCredentialIds].
     */
    val selectedCredentialOptions: List<PresentationCredentialSelection> = emptyList(),
    /** Optional selectively disclosable claim paths for the selected credentials. */
    val selectedDisclosureOptions: List<PresentationDisclosureSelection>? = null,
    /**
     * Legacy credential IDs grouped by DCQL query ID (from match-credentials-from-store).
     * Used when [selectedCredentialOptions] is empty.
     */
    val selectedCredentialIds: Map<String, List<String>> = emptyMap(),
    val key: DirectSerializedKey? = null,
    val keyId: String? = null,
    /** DID to use as holder binding. Defaults to the wallet's default DID. */
    val did: String? = null,
) : VpRequestSource

internal fun BuildVpTokenRequest.resolveSelectedCredentialOptions(): List<PresentationCredentialSelection> =
    resolveSelectedCredentialOptions(selectedCredentialOptions, selectedCredentialIds)

/** Shared selection precedence for construction, status review and usage accounting. */
fun resolveSelectedCredentialOptions(
    selectedCredentialOptions: List<PresentationCredentialSelection>,
    selectedCredentialIds: Map<String, List<String>>,
): List<PresentationCredentialSelection> {
    if (selectedCredentialOptions.isNotEmpty()) return selectedCredentialOptions
    return selectedCredentialIds.flatMap { (queryId, credentialIds) ->
        credentialIds.map { credentialId ->
            PresentationCredentialSelection(queryId = queryId, credentialId = credentialId)
        }
    }
}

@Serializable
data class BuildVpTokenResult(
    /** The serialized `vp_token` JSON string, ready for [SendAuthorizationResponseRequest]. */
    val vpToken: String,
    /** The Self-Issued ID Token for SIOPv2 flows, or null for plain vp_token flows. */
    val idToken: String? = null,
)

/**
 * Request to send the authorization response to the verifier.
 *
 * Final step of the manual presentation flow. [requestUrl] is re-resolved and revalidated
 * so response destination / mode / encryption come from the verifier, not the client.
 */
@Serializable
data class SendAuthorizationResponseRequest(
    /**
     * Original OpenID4VP request URL from preview.
     * Re-resolved on every call; do not echo the preview [AuthorizationRequest].
     */
    override val requestUrl: Url,
    /** The VP token from [buildVpToken]. */
    val vpToken: String,
    /** The ID token from [buildVpToken], or null. */
    val idToken: String? = null,
) : VpRequestSource
