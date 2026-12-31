@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.wallet2.handlers

import id.walt.errors.ClientFacingError
import id.walt.errors.HttpStatusError
import id.walt.errors.ClientStateConflictException
import id.walt.errors.ClientRequestException
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.credentials.signatures.sdjwt.locatedDisclosures
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.wallet2.status.reviewGuard
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import id.waltid.openid4vp.wallet.presentation.PresentationReviewGuard
import id.waltid.openid4vp.wallet.presentation.withRegistrationValidity
import id.waltid.openid4vp.wallet.presentation.SelfIssuedIdTokenBuilder
import id.walt.wallet2.consent.*

import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.waltid.openid4vp.wallet.presentation.ScaPresentationAuthorizer
import kotlinx.coroutines.CancellationException
import id.waltid.openid4vp.wallet.PresentationKeys
import id.waltid.openid4vp.wallet.WalletPresentationIntegrationApi
import id.walt.wallet2.data.HolderDidPolicy
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.status.CredentialStatusIssue
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.crypto2.keys.KeyUsage
import id.walt.wallet2.history.*
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.RequiredCredentialUnavailableException
import id.walt.dcql.models.DcqlQuery
import id.walt.holderpolicies.HolderPolicy
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.transactiondata.DecodedTransactionData
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletKeyStoreEntry
import id.walt.wallet2.data.WalletSessionEvent
import id.walt.wallet2.data.resolveHolderKey
import id.walt.wallet2.data.resolveKeyMaterial
import id.walt.wallet2.status.WalletCredentialStatusSnapshot
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import id.waltid.openid4vp.wallet.CredentialPresentationKey
import id.waltid.openid4vp.wallet.CredentialPresentationKeyResolver
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import id.waltid.openid4vp.wallet.DcApiMissingNonceException
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.PresentationRequestError
import id.waltid.openid4vp.wallet.PresentationRequestValidationResult
import id.waltid.openid4vp.wallet.PresentationRequestValidator
import id.waltid.openid4vp.wallet.PresentationValidationTransport
import id.waltid.openid4vp.wallet.ResolvedDcApiRequest
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.waltid.openid4vp.wallet.WalletPresentationFormatRegistry
import id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.*
import kotlin.jvm.JvmInline
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

private val log = KotlinLogging.logger {}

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

/**
 * Opaque identifier binding a presentation action to one resolved request.
 *
 * @constructor Preserve the nonblank token returned by the wallet. Wrapping a string creates no session.
 */
@Serializable
@JvmInline
value class PresentationPreviewHandle(
    /** Private, short-lived lookup token for the same open wallet. */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "Presentation preview handle must not be blank" }
    }

    /** Domain-separated public identifier for this operation. It cannot authorize a presentation. */
    val historyEntryId: String get() = org.kotlincrypto.hash.sha2.SHA256()
        .digest(("walt.id/presentation/history/v1/" + value).encodeToByteArray()).toHexString()

    /** Redacts the private token. */
    override fun toString(): String = "PresentationPreviewHandle(<redacted>)"
}

// ---------------------------------------------------------------------------
// Handler
// ---------------------------------------------------------------------------

/**
 * Shared OpenID4VP 1.0 handlers for wallet engines and server integrations.
 *
 * Mobile apps should use the [wallet presentation flow](https://docs.walt.id/community-stack/mobile-wallet/present-credentials).
 * Keep its wallet-issued review with the recipient and ask the holder before submitting it.
 *
 * - [previewPresentationWithTrust], [retainPresentationReview] and [submitReviewedPresentation] reuse
 *   one resolution and check the approved inputs. Use [discardPreview] for silent dismissal.
 * - [presentCredential] and its isolated variants select and sign automatically. The caller owns consent.
 *   Only overloads accepting a policy flow install holder policies.
 * - [previewPresentationStateless], [buildVpToken] and [sendAuthorizationResponse] resolve the URL on
 *   separate calls. A referenced request can change. Use this path only if the caller independently binds
 *   each resolution, proof and destination to the approved terms.
 *
 * A preview can fetch the request, resolve verifier identity and look up credential type metadata.
 * A direct post can reach the verifier even when no usable reply returns. Reconcile uncertain delivery
 * before retrying. Deliver a prepared URL or form separately and check verifier acceptance in either case.
 * See [OpenID4VP selection](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-6.4)
 * and [response modes](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-8).
 */
@OptIn(WalletPresentationIntegrationApi::class)
object WalletPresentationHandler {
    private const val INVALID_DC_API_SELECTION = "The selected registry entries no longer satisfy this request"

    internal sealed interface PreviewedPresentation {
        val observedAt: kotlin.time.Instant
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
            /** Keep the validated profiles and schemas with the reviewed request. */
            val transactionDataRegistry: TransactionDataTypeRegistry = TransactionDataTypeRegistry(),
        ) : PreviewedPresentation {
            override val observedAt = kotlin.time.Clock.System.now()
            // The review guard captures the wallet. Only its identity belongs in the preview cache.
            internal var reviewToken: Any? = null
            internal val paymentConsent = RetainedPaymentConsent()
        }

        data class Invalid(
            override val requestUrl: Url,
            override val resolvedAuthorizationRequest: ResolvedAuthorizationRequest,
            val error: PresentationRequestError,
        ) : PreviewedPresentation {
            override val observedAt = kotlin.time.Clock.System.now()
        }
    }

    // responseMode is mutable. A preview caller must not be able to downgrade a retained encrypted refusal.
    private fun ResolvedAuthorizationRequest.refusalSnapshot(): ResolvedAuthorizationRequest = when (this) {
        is ResolvedAuthorizationRequest.Plain -> copy(authorizationRequest = authorizationRequest.copy())
        is ResolvedAuthorizationRequest.UnsignedRequestObject -> copy(authorizationRequest = authorizationRequest.copy())
        is ResolvedAuthorizationRequest.AuthenticatedRequestObject -> copy(authorizationRequest = authorizationRequest.copy())
    }

    private val previewedAuthorizationRequests =
        PreviewSessionStore<PreviewedPresentation>(sessionName = "Presentation")
    private val previewedDcApiRequests =
        PreviewSessionStore<PreviewedDcApiRequest>(sessionName = "Digital Credentials presentation")

    private data class PreviewedDcApiRequest(
        val request: ResolvedDcApiRequest,
        val allowedCredentialIds: Set<String>,
        val transactionDataRegistry: TransactionDataTypeRegistry,
        val pickerCoversDisclosure: ((AuthorizationRequest, StoredCredential, PresentationCredentialClaims) -> Boolean)?,
    ) {
        var reviewToken: Any? = null
        val paymentConsent = RetainedPaymentConsent()
        val historyEvent = presentationAttempt(request.authenticatedRequest).let { event ->
            event.copy(facts = event.facts.copy(operation = "Digital Credentials API",
                requested = request.authorizationRequest.dcqlQuery.requestedHistoryPaths()))
        }
    }

    /**
     * Automatically selects from the wallet stores, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Uses default trust and transaction settings.
     */
    suspend fun presentCredential(
        wallet: Wallet,
        request: PresentCredentialRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
    ): WalletPresentResult = presentCredential(
        wallet, request, onEvent, TransactionDataTypeRegistry(), beforeCredentialsUsed = {},
    )

    /**
     * Automatically selects from the wallet stores, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Uses default settings.
     * [beforeCredentialsUsed] receives the selected count before proof construction. Throw to stop.
     */
    suspend fun presentCredential(
        wallet: Wallet,
        request: PresentCredentialRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        beforeCredentialsUsed: suspend (Int) -> Unit,
    ): WalletPresentResult = presentCredential(
        wallet, request, onEvent, TransactionDataTypeRegistry(), beforeCredentialsUsed,
    )

    /**
     * Automatically selects from the wallet stores, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. [transactionDataTypeRegistry] selects the supported profiles.
     */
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

    /**
     * Automatically selects from the wallet stores, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Supply the accepted transaction profiles.
     * [beforeCredentialsUsed] receives the selected count before proof construction. Throw to stop.
     */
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

    /**
     * Automatically selects from the wallet stores, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Configure verifier trust, audience and unsigned request policy explicitly.
     * No holder policy flow is installed. [beforeCredentialsUsed] receives the selected count before proof construction. Throw to stop.
     */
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

    /**
     * Automatically selects from the wallet stores, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Configure verifier trust, audience and unsigned request policy explicitly.
     * Supplied holder policies are evaluated. Set [PresentCredentialRequest.runPolicies] to true to enforce denial.
     * [beforeCredentialsUsed] receives the selected count before proof construction. Throw to stop.
     */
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
                // Timed and counted: the presentation flow is believed to run this selection more than
                // once per presentation (see submitPresentation and buildVpToken), and each pass reads,
                // parses and DCQL-matches the wallet's credentials again.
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
     * Automatically selects from the supplied inline records, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Uses default trust and transaction settings.
     */
    suspend fun presentCredentialIsolated(
        wallet: Wallet,
        request: PresentCredentialIsolatedRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
    ): WalletPresentResult = presentCredentialIsolated(
        wallet, request, onEvent, TransactionDataTypeRegistry(), beforeCredentialsUsed = {},
    )

    /**
     * Automatically selects from the supplied inline records, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Uses default settings.
     * [beforeCredentialsUsed] receives the selected count before proof construction. Throw to stop.
     */
    suspend fun presentCredentialIsolated(
        wallet: Wallet,
        request: PresentCredentialIsolatedRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        beforeCredentialsUsed: suspend (Int) -> Unit,
    ): WalletPresentResult = presentCredentialIsolated(
        wallet, request, onEvent, TransactionDataTypeRegistry(), beforeCredentialsUsed,
    )

    /**
     * Automatically selects from the supplied inline records, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. [transactionDataTypeRegistry] selects the supported profiles.
     */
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

    /**
     * Automatically selects from the supplied inline records, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Supply the accepted transaction profiles.
     * [beforeCredentialsUsed] receives the selected count before proof construction. Throw to stop.
     */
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

    /**
     * Automatically selects from the supplied inline records, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Configure verifier trust, audience and unsigned request policy explicitly.
     * No holder policy flow is installed. [beforeCredentialsUsed] receives the selected count before proof construction. Throw to stop.
     */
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

    /**
     * Automatically selects from the supplied inline records, signs and posts or prepares a handoff.
     * The caller must authorize this use before calling. Configure verifier trust, audience and unsigned request policy explicitly.
     * [holderPoliciesToRun] must allow the selected inline records when supplied.
     * [beforeCredentialsUsed] receives the selected count before proof construction. Throw to stop.
     */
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

        val credentialsById = request.credentials.mapIndexed { idx, stored -> idx.toString() to stored }.toMap()

        val result = wallet.presentWithKeyMaterial(
            keyMaterial = keyMaterial,
            requestedDid = request.did,
            presentationRequestUrl = request.requestUrl,
            selectCredentialsForQuery = { query ->
                val candidates = credentialsById.mapNotNull { (id, stored) -> stored.toDcqlCandidate(id, query) }
                DcqlMatcher.match(query, candidates.map { it.credential }, candidates.matchingContext()).getOrThrow()
                    .also { onEvent(WalletSessionEvent.presentation_credentials_selected) }
            },
            runPolicies = holderPoliciesToRun != null,
            holderPoliciesToRun = holderPoliciesToRun,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            clientIdTrustConfiguration = clientIdTrustConfiguration,
            beforeCredentialsUsed = beforeCredentialsUsed,
            isolated = credentialsById,
            expectedRequestObjectAudience = expectedRequestObjectAudience,
            unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        )

        return result.emitPresentationOutcome(onEvent)
    }

    /**
     * Resolves a URL once with default verifier trust and retains it for this wallet. Matching can read stores
     * and fetch type metadata before the holder chooses. Use [previewPresentationWithTrust] for custom trust.
     */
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

    /**
     * Resolves and retains a request under the supplied verifier policy. The unsigned policy permits supported
     * plain requests by default. Inspect the resolved authentication and bound destination before offering a reply.
     * Use [retainPresentationReview] for approval, [rejectPresentation] for an explicit refusal or [discardPreview] locally.
     */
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
        return previewPresentationWithTrust(wallet, request, onEvent, { transactionDataTypeRegistry },
            clientIdTrustConfiguration, expectedRequestObjectAudience, unsignedRequestObjectPolicy)
    }

    suspend fun previewPresentationWithTrust(
        wallet: Wallet,
        request: PreviewPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: suspend (AuthorizationRequest) -> TransactionDataTypeRegistry,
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
            transactionDataTypeRegistry = TransactionDataTypeRegistry(),
            transactionDataTypeRegistryProvider = transactionDataTypeRegistry,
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
        transactionDataTypeRegistryProvider: (suspend (AuthorizationRequest) -> TransactionDataTypeRegistry)? = null,
    ): PreviewPresentationResult {
        onEvent(WalletSessionEvent.presentation_request_parsed)
        val resolvedAuthorizationRequest = try { resolveAuthorizationRequest(request.requestUrl) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            val attempt = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(HistoryOutcome.Failed,
                HistoryReason.RequestNotVerified))
            wallet.history?.record(attempt)
            throw e
        }
        val authorizationRequest = resolvedAuthorizationRequest.authorizationRequest
        val transactionDataTypeRegistry = transactionDataTypeRegistryProvider?.invoke(authorizationRequest) ?: transactionDataTypeRegistry
        val validation = PresentationRequestValidator.validate(
            resolvedRequest = resolvedAuthorizationRequest,
            transactionDataTypeRegistry = transactionDataTypeRegistry,
            formatCapabilities = { executionKey().presentationCapabilities() },
        )
        if (validation is PresentationRequestValidationResult.Invalid) {
            val handle = rememberPreviewedAuthorizationRequest(
                wallet = wallet,
                preview = PreviewedPresentation.Invalid(
                    requestUrl = request.requestUrl,
                    resolvedAuthorizationRequest = resolvedAuthorizationRequest.refusalSnapshot(),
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
                    requestUrl = request.requestUrl,
                    resolvedAuthorizationRequest = resolvedAuthorizationRequest.refusalSnapshot(),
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
                requestUrl = request.requestUrl,
                resolvedAuthorizationRequest = resolvedAuthorizationRequest,
                keyId = executionKey().keyId,
                transactionDataRegistry = transactionDataTypeRegistry.copy(types = transactionDataTypeRegistry.types.toSet()),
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

    /**
     * Validates the platform request and its origin, then offers eligible cards for app review.
     * Use [retainDcApiPresentationReview] before preparing a platform response.
     */
    suspend fun previewDcApiPresentation(
        wallet: Wallet,
        request: PreviewDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
    ): PreviewDcApiPresentationResult = previewDcApiPresentation(
        wallet, request, onEvent, transactionDataTypeRegistry, clientIdTrustConfiguration, null,
    )

    /**
     * Retains the platform selection alongside the verified request. [pickerCoversDisclosure] must check
     * the version the platform displayed. Capture only the registration identifiers in this callback.
     */
    suspend fun previewDcApiPresentation(
        wallet: Wallet,
        request: PreviewDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        pickerCoversDisclosure: ((AuthorizationRequest, StoredCredential, PresentationCredentialClaims) -> Boolean)?,
    ): PreviewDcApiPresentationResult {
        return previewDcApiPresentation(wallet, request, onEvent, { transactionDataTypeRegistry }, clientIdTrustConfiguration, pickerCoversDisclosure)
    }

    suspend fun previewDcApiPresentation(
        wallet: Wallet,
        request: PreviewDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: suspend (AuthorizationRequest) -> TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        pickerCoversDisclosure: ((AuthorizationRequest, StoredCredential, PresentationCredentialClaims) -> Boolean)? = null,
    ): PreviewDcApiPresentationResult = when (val outcome = previewDcApi(
        wallet, request, onEvent, transactionDataTypeRegistry, clientIdTrustConfiguration, pickerCoversDisclosure,
        returnOutcomes = false,
    )) {
        is PreviewDcApiPresentationOutcome.Ready -> outcome.preview
        is PreviewDcApiPresentationOutcome.RequestError -> throw IllegalArgumentException(outcome.error.message)
        PreviewDcApiPresentationOutcome.HolderInteractionRequired -> throw IllegalArgumentException(INVALID_DC_API_SELECTION)
    }

    /**
     * Like [previewDcApiPresentation], with outcomes for a missing nonce, invalid transaction data
     * or an unmet requirement after complete, unrestricted discovery. Authentication failures,
     * wallet failures and ambiguous selection can still throw. The holder decides whether to reply.
     */
    suspend fun previewDcApiPresentationOutcome(
        wallet: Wallet,
        request: PreviewDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        pickerCoversDisclosure: ((AuthorizationRequest, StoredCredential, PresentationCredentialClaims) -> Boolean)? = null,
    ): PreviewDcApiPresentationOutcome = previewDcApi(
        wallet, request, onEvent, { transactionDataTypeRegistry }, clientIdTrustConfiguration, pickerCoversDisclosure,
        returnOutcomes = true,
    )

    private suspend fun previewDcApi(
        wallet: Wallet,
        request: PreviewDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        resolveTransactionDataRegistry: suspend (AuthorizationRequest) -> TransactionDataTypeRegistry,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        pickerCoversDisclosure: ((AuthorizationRequest, StoredCredential, PresentationCredentialClaims) -> Boolean)?,
        returnOutcomes: Boolean,
    ): PreviewDcApiPresentationOutcome {
        onEvent(WalletSessionEvent.presentation_request_parsed)
        val resolvedRequest = try {
            DcApiWallet.resolveRequest(request.protocol, request.data, request.origin, clientIdTrustConfiguration)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            wallet.history?.record(WalletHistoryEvent(type = "Presentation",
                facts = HistoryFacts(HistoryOutcome.Failed, HistoryReason.RequestNotVerified, operation = "Digital Credentials API")))
            if (failure is DcApiMissingNonceException) {
                return PreviewDcApiPresentationOutcome.RequestError(
                    request, failure.responseMode,
                    PresentationRequestError(OID4VPErrorCode.INVALID_REQUEST, requireNotNull(failure.message)),
                )
            }
            throw failure
        }
        val authorizationRequest = resolvedRequest.authorizationRequest
        val transactionDataTypeRegistry = resolveTransactionDataRegistry(authorizationRequest)
        suspend fun resolveCapabilities() = wallet.resolveKeyMaterial(keyId = null, crypto2Usages = setOf(KeyUsage.SIGN))
            ?.presentationCapabilities() ?: WalletPresentationFormatRegistry.defaultCapabilities()

        // The throwing API has always surfaced key-store failures before transaction or encryption errors.
        val legacyCapabilities = if (returnOutcomes) null else resolveCapabilities()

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
            if (validation.error.code == OID4VPErrorCode.INVALID_TRANSACTION_DATA) {
                return PreviewDcApiPresentationOutcome.RequestError(
                    request, requireNotNull(authorizationRequest.responseMode), validation.error,
                )
            }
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
        val defaultCapabilities = legacyCapabilities ?: resolveCapabilities()
        val resolveMdocHolderKey = wallet.mdocHolderKeyResolver()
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
        val selection = selectFromSnapshot(wallet, query, storedById.values.toList(), useWalletCredentialIds = true)
        val holderKeyEligibility = wallet.holderKeyEligibleMatches(selection.matches, storedById)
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
                storedById[option.credentialId]?.mdocCapabilities(resolveMdocHolderKey)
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
        val requirementsSatisfied = credentialRequirements.satisfiedBy(offeredQueryIds)
        if (!requirementsSatisfied) {
            holderKeyEligibility.bindingFailureForUnsatisfiedRequirements(
                requirements = credentialRequirements,
                availableCredentialQueryIds = offeredQueryIds,
            )?.let { throw it }
        }
        if (credentialOptions.isEmpty()) {
            holderKeyEligibility.firstBindingFailure()?.let { throw it }
        }
        // A cancelled child of a merged store flow can look like an empty store.
        if (returnOutcomes && !requirementsSatisfied &&
            request.eligibleCredentialIds == null && pickerCoversDisclosure == null && wallet.credentialStores.size == 1 &&
            holderKeyEligibility.bindingFailuresByQueryId.isEmpty() && offeredQueryIds == matched.keys &&
            selection.completeDiscovery(query, storedCredentials)
        ) {
            // Request validation checks for any common format. Each required combination
            // must also have a supported alternative before we can diagnose a missing card.
            val supportedQueryIds = query.credentials.mapNotNullTo(mutableSetOf()) { item ->
                val format = WalletPresentationFormatRegistry.resolve(item.format.id.first()) ?: return@mapNotNullTo null
                item.id.takeIf {
                    WalletPresentationFormatRegistry.supportsFormat(
                        format, resolvedRequest.effectiveClientMetadata?.vpFormatsSupported, formatCapabilities,
                    )
                }
            }
            if (credentialRequirements.satisfiedBy(supportedQueryIds)) {
                return PreviewDcApiPresentationOutcome.HolderInteractionRequired
            }
        }
        require(credentialOptions.isNotEmpty() && requirementsSatisfied) { INVALID_DC_API_SELECTION }
        val dcPreview = PreviewedDcApiRequest(
            request = resolvedRequest,
            allowedCredentialIds = credentialOptions.mapTo(mutableSetOf()) { it.credentialId },
            transactionDataRegistry = transactionDataTypeRegistry.copy(types = transactionDataTypeRegistry.types.toSet()),
            pickerCoversDisclosure = pickerCoversDisclosure,
        )
        val requestId = previewedDcApiRequests.create(wallet.presentationScope, dcPreview)
        try {
            wallet.history?.record(dcPreview.historyEvent)
        } catch (failure: Throwable) {
            withContext(NonCancellable) { previewedDcApiRequests.discard(wallet.presentationScope, requestId) }
            throw failure
        }

        return PreviewDcApiPresentationOutcome.Ready(PreviewDcApiPresentationResult(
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
        ))
    }

    /**
     * Captures the effective disclosure, status, identity and transaction terms for one retained request.
     * Payment review can fetch issuer instructions. Beginning a new review supersedes earlier approval, even on failure.
     * Show these values with the original recipient and pass only the approved review to [submitReviewedPresentation].
     */
    suspend fun retainPresentationReview(
        wallet: Wallet, selection: SubmitPresentationRequest, policy: PaymentConsentPolicy,
    ): RetainedPresentationReview<SubmitPresentationRequest> = previewedAuthorizationRequests.prepare(wallet.presentationScope, selection.previewHandle.value) { preview ->
        require(preview is PreviewedPresentation.Ready) { "Cannot review an invalid presentation" }
        preview.reviewToken = null
        require(selection.keyId == null || selection.keyId == preview.keyId) { "The signing key must match the preview" }
        val request = selection.copy(selectedCredentialOptions = selection.selectedCredentialOptions.toList(),
            selectedDisclosureOptions = selection.selectedDisclosureOptions?.toList())
        retainReview(wallet, request, preview.resolvedAuthorizationRequest.requestWithEffectiveMetadata,
            request.selectedCredentialOptions, request.selectedDisclosureOptions, preview.keyId, request.did, policy,
            unsigned = preview.resolvedAuthorizationRequest !is ResolvedAuthorizationRequest.AuthenticatedRequestObject,
        ).also { preview.reviewToken = it.token }
    }

    /** Captures one Digital Credentials decision. A later review supersedes this one, even if preparation fails. */
    suspend fun retainDcApiPresentationReview(
        wallet: Wallet, selection: SubmitDcApiPresentationRequest, policy: PaymentConsentPolicy,
    ): RetainedPresentationReview<SubmitDcApiPresentationRequest> =
        previewedDcApiRequests.prepare(wallet.presentationScope, selection.requestId) { preview ->
            preview.reviewToken = null
            val request = selection.copy(selectedCredentialOptions = selection.selectedCredentialOptions.toList(),
                selectedDisclosureOptions = selection.selectedDisclosureOptions?.toList())
            require(request.selectedCredentialOptions.all { it.credentialId in preview.allowedCredentialIds }) {
                "A selected credential was not offered by the retained Digital Credentials preview"
            }
            val authorization = preview.request.authorizationRequest.copy(clientMetadata = preview.request.encryptionMetadata)
            retainReview(wallet, request, authorization, request.selectedCredentialOptions, request.selectedDisclosureOptions,
                null, request.did, policy, unsigned = preview.request.protocol == DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED,
                pickerCoversDisclosure = preview.pickerCoversDisclosure,
            ).also { preview.reviewToken = it.token }
        }

    private suspend fun <R> retainReview(
        wallet: Wallet,
        request: R,
        authorization: AuthorizationRequest,
        credentials: List<PresentationCredentialSelection>,
        disclosures: List<PresentationDisclosureSelection>?,
        keyId: String?,
        did: String?,
        policy: PaymentConsentPolicy,
        unsigned: Boolean,
        pickerCoversDisclosure: ((AuthorizationRequest, StoredCredential, PresentationCredentialClaims) -> Boolean)? = null,
    ): RetainedPresentationReview<R> {
        val query = requireNotNull(authorization.dcqlQuery)
        suspend fun load() = presentationInputs(wallet, query, credentials, disclosures, keyId, did)
        val inputs = load()
        val selected = inputs.selected
        val transactions = selectedTransactions(authorization.transactionData.orEmpty(), credentials)
        wallet.presentationKeys(inputs.key, did, authorization, selected.matches, isolated = inputs.records)
        val claims = inputs.review(authorization)
        val checkDisclosure = inputs.retainedCheck(claims)
        val ids = credentials.mapTo(mutableSetOf()) { it.credentialId }
        val statusService = wallet.credentialStatuses()
        val statuses = statusService.selectedStatuses(ids)
        val statusGuard = statusService.reviewGuard(ids, statuses.associate { it.reference.credentialId to it.presentation.advisoryRevision })
        statusGuard.check()
        val snapshot = WalletCredentialStatusSnapshot(statuses.first().evaluatedAt, statuses)
        val consent = RetainedPaymentConsent()
        val payment = consent.prepare(authorization, selected.matches, credentials, disclosures, inputs.key, policy,
            holderDid = inputs.did, requiresUnsignedRequestWarning = unsigned, typeMetadataSnapshots = selected.typeMetadataSnapshots)
        val mdocSigner = if (payment == null && transactions.any { it.type == TS12_PAYMENT_TYPE }) {
            policy.mdocPaymentSigner ?: consentFailure(PaymentConsentFailure.UNSUPPORTED_PAYMENT)
        } else null
        val record = inputs.records.values.singleOrNull()
        val contribution = claims.credentials.singleOrNull()
        val covered = pickerCoversDisclosure != null && record != null && contribution != null &&
            claims.idTokenSubject == null && authorization.transactionData.isNullOrEmpty() &&
            statuses.singleOrNull()?.presentation?.issue == CredentialStatusIssue.NONE &&
            pickerCoversDisclosure(authorization, record, contribution)
        return RetainedPresentationReview(
            claims, snapshot, payment, transactions, unsigned, mdocSigner, wallet, request, requiresAppReview = !covered,
        ) {
            statusGuard.check()
            val current = checkedPresentationInputs(::load, checkDisclosure)
            consent.confirm(payment?.revision, authorization, current.selected.matches, credentials, disclosures,
                current.key, policy, holderDid = current.did, consume = false)
            current
        }
    }

    /**
     * Projects effective claims without signing or consuming the preview. The projection gives no submission authority.
     * Use [retainPresentationReview] to bind consent to the selected records, identity, advisories and payment.
     */
    suspend fun reviewPresentation(
        wallet: Wallet,
        request: SubmitPresentationRequest,
    ): PreparedPresentationReview = previewedAuthorizationRequests.prepare(wallet.presentationScope, request.previewHandle.value) { preview ->
        require(preview is PreviewedPresentation.Ready) { "Cannot review an invalid presentation" }
        require(request.keyId == null || request.keyId == preview.keyId) { "The signing key must match the reviewed key" }
        val authorization = preview.resolvedAuthorizationRequest.requestWithEffectiveMetadata
        val inputs = presentationInputs(wallet, requireNotNull(authorization.dcqlQuery),
            request.selectedCredentialOptions, request.selectedDisclosureOptions, preview.keyId, request.did)
        selectedTransactions(authorization.transactionData.orEmpty(), request.selectedCredentialOptions)
        wallet.presentationKeys(inputs.key, request.did, authorization, inputs.selected.matches, isolated = inputs.records)
        inputs.review(authorization)
    }

    /**
     * Projects claims for a retained platform request without consuming it. Use [retainDcApiPresentationReview]
     * to capture a decision that [submitReviewedDcApiPresentation] can check.
     */
    suspend fun reviewDcApiPresentation(
        wallet: Wallet,
        request: SubmitDcApiPresentationRequest,
    ): PreparedPresentationReview = previewedDcApiRequests.prepare(wallet.presentationScope, request.requestId) { preview ->
        require(request.selectedCredentialOptions.all { it.credentialId in preview.allowedCredentialIds }) {
            "A selected credential was not offered by the retained Digital Credentials preview"
        }
        val authorization = preview.request.authorizationRequest
        val inputs = presentationInputs(wallet, requireNotNull(authorization.dcqlQuery),
            request.selectedCredentialOptions, request.selectedDisclosureOptions, null, request.did)
        selectedTransactions(authorization.transactionData.orEmpty(), request.selectedCredentialOptions)
        wallet.presentationKeys(inputs.key, request.did, authorization, inputs.selected.matches, isolated = inputs.records)
        inputs.review(authorization.copy(clientMetadata = preview.request.encryptionMetadata))
    }

    /** Prepares metadata-driven consent under the retained URL preview's exclusive lease. */
    suspend fun preparePaymentConsent(
        wallet: Wallet,
        request: SubmitPresentationRequest,
        policy: PaymentConsentPolicy,
    ): PreparedPaymentConsent? = previewedAuthorizationRequests.prepare(wallet.presentationScope, request.previewHandle.value) { preview ->
        require(preview is PreviewedPresentation.Ready) { "Cannot prepare an invalid presentation" }
        require(request.keyId == null || request.keyId == preview.keyId) { "The signing key must match the reviewed key" }
        val authorization = preview.resolvedAuthorizationRequest.authorizationRequest
        val inputs = presentationInputs(wallet, requireNotNull(authorization.dcqlQuery),
            request.selectedCredentialOptions, request.selectedDisclosureOptions, preview.keyId, request.did)
        val selected = inputs.selected
        selectedTransactions(authorization.transactionData.orEmpty(), request.selectedCredentialOptions)
        preview.paymentConsent.prepare(authorization, selected.matches, request.selectedCredentialOptions,
            request.selectedDisclosureOptions, inputs.key, policy,
            holderDid = inputs.did,
            requiresUnsignedRequestWarning = preview.resolvedAuthorizationRequest !is ResolvedAuthorizationRequest.AuthenticatedRequestObject,
            typeMetadataSnapshots = selected.typeMetadataSnapshots)
    }

    /** Prepares metadata-driven consent for an existing DC API preview without consuming it. */
    suspend fun prepareDcApiPaymentConsent(
        wallet: Wallet,
        request: SubmitDcApiPresentationRequest,
        policy: PaymentConsentPolicy,
    ): PreparedPaymentConsent? = previewedDcApiRequests.prepare(wallet.presentationScope, request.requestId) { preview ->
        require(request.selectedCredentialOptions.all { it.credentialId in preview.allowedCredentialIds }) {
            "A selected credential was not offered by the retained Digital Credentials preview"
        }
        val authorization = preview.request.authorizationRequest
        val inputs = presentationInputs(wallet, requireNotNull(authorization.dcqlQuery),
            request.selectedCredentialOptions, request.selectedDisclosureOptions, null, request.did)
        val selected = inputs.selected
        selectedTransactions(authorization.transactionData.orEmpty(), request.selectedCredentialOptions)
        preview.paymentConsent.prepare(authorization, selected.matches, request.selectedCredentialOptions,
            request.selectedDisclosureOptions, inputs.key, policy,
            holderDid = inputs.did,
            requiresUnsignedRequestWarning = preview.request.protocol == DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED,
            typeMetadataSnapshots = selected.typeMetadataSnapshots)
    }

    /** Dismissal cancels any active DC API authorization and invalidates its consent. */
    suspend fun discardDcApiPreview(wallet: Wallet, requestId: String) {
        previewedDcApiRequests.discard(wallet.presentationScope, requestId)
    }

    private suspend fun presentationInputs(
        wallet: Wallet,
        query: DcqlQuery,
        credentials: List<PresentationCredentialSelection>,
        disclosures: List<PresentationDisclosureSelection>?,
        keyId: String?,
        did: String?,
    ): PresentationInputs {
        credentials.requireValidPresentationCredentialSelection()
        require(query.acceptsSelection(credentials.mapTo(mutableSetOf()) { it.queryId })) {
            "Selected credentials do not satisfy the presentation requirements"
        }
        val ids = credentials.mapTo(linkedSetOf()) { it.credentialId }
        val records = wallet.presentationCredentials(ids)
        val byId = records.associateBy { it.id }
        require(byId.size == records.size) { "A selected credential ID is ambiguous across stores" }
        val selection = selectFromSnapshot(wallet, query, records, useWalletCredentialIds = true)
        val selected = selection.matches.selectCredentialOptions(credentials, disclosures)
        val key = wallet.resolveKeyMaterial(keyId, setOf(KeyUsage.SIGN))
        if (key == null) {
            if (keyId != null) throw PresentationReviewChangedException()
            throw WalletSigningKeyUnavailableException("Presentation signing key is unavailable")
        }
        return PresentationInputs(key, did ?: wallet.defaultDid(), selection.copy(matches = selected), byId)
    }

    /**
     * Rematches a retained URL request, signs and posts or prepares the response. The caller owns fresh consent.
     * This overload accepts no payment authorizer. Prefer [submitReviewedPresentation] for wallet-issued approval.
     */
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

    /**
     * Checks the selected credential status revisions before and during submission. A changed advisory requires
     * fresh consent. The caller still owns the other displayed values. Use [submitReviewedPresentation] to check them too.
     */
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

    /**
     * Submits selections under a retained request. The caller owns the displayed terms and trusted authorization.
     * When configuring payment consent, pass its matching revision. Use [submitReviewedPresentation] for a bound review.
     */
    suspend fun submitPresentation(
        wallet: Wallet,
        request: SubmitPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        scaAuthorizer: WalletScaPresentationAuthorizer?,
        paymentConsentPolicy: PaymentConsentPolicy? = null,
    ): WalletPresentResult = submitResolvedPresentation(wallet, request, onEvent, transactionDataTypeRegistry, scaAuthorizer, paymentConsentPolicy, null)

    /**
     * Checks the current wallet-issued decision before signing and delivery. A changed review or status requires
     * fresh consent. A started submission can consume the preview even on failure. Check uncertain delivery
     * with the verifier before starting again. Deliver a prepared URL or form separately.
     */
    suspend fun submitReviewedPresentation(
        wallet: Wallet, review: RetainedPresentationReview<SubmitPresentationRequest>,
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
        paymentConsentPolicy: PaymentConsentPolicy?, review: RetainedPresentationReview<SubmitPresentationRequest>?,
    ): WalletPresentResult {
        request.selectedCredentialOptions.requireValidPresentationCredentialSelection()
        val statusReviewed = currentCoroutineContext()[PresentationReviewGuard] != null
        suspend fun execute(block: suspend (PreviewedPresentation) -> WalletPresentResult): WalletPresentResult =
            if (statusReviewed) previewedAuthorizationRequests.useStatusReviewedOnce(wallet.presentationScope, request.previewHandle.value, validate = {
                if (review != null && (it as? PreviewedPresentation.Ready)?.reviewToken !== review.token) throw PresentationReviewChangedException()
            }, block = block)
            else previewedAuthorizationRequests.useOnce(wallet.presentationScope, request.previewHandle.value, validate = { cached ->
                require(cached is PreviewedPresentation.Ready) { "Cannot submit an invalid presentation request; reject it or dismiss it locally" }
            }, block = block)
        return execute { preview ->
            val ready = preview as? PreviewedPresentation.Ready
                ?: error("Unexpected presentation preview state")
            if (review?.requiresPaymentApproval == true) ready.reviewToken = null
            require(request.keyId == null || request.keyId == ready.keyId) { "The signing key must match the reviewed key" }
            val resolvedAuthorizationRequest = ready.resolvedAuthorizationRequest
            selectedTransactions(
                resolvedAuthorizationRequest.authorizationRequest.transactionData.orEmpty(),
                request.selectedCredentialOptions,
            )

            onEvent(WalletSessionEvent.presentation_request_parsed)

            // Check the values handed to the signer. A second store lookup could return a different record.
            val inputs = review?.checkedInputs?.invoke() ?: presentationInputs(wallet,
                checkNotNull(resolvedAuthorizationRequest.authorizationRequest.dcqlQuery) { "Ready presentation has no DCQL query" }, request.selectedCredentialOptions,
                request.selectedDisclosureOptions, ready.keyId, request.did)
            val selected = inputs.selected
            val keyMaterial = inputs.key
            val approvedPayment = paymentConsentPolicy?.let { policy ->
                ready.paymentConsent.confirm(request.paymentConsentRevision, resolvedAuthorizationRequest.authorizationRequest,
                    selected.matches, request.selectedCredentialOptions, request.selectedDisclosureOptions, keyMaterial, policy,
                    holderDid = inputs.did)
            }

            val result = wallet.presentWithKeyMaterial(
                keyMaterial = keyMaterial,
                requestedDid = request.did,
                presentationRequestUrl = preview.requestUrl,
                resolvedAuthorizationRequest = resolvedAuthorizationRequest,
                isolated = inputs.records,
                retainedEvent = wallet.history?.let {
                    preview.historyEvent(request.previewHandle).withReview(approvedPayment, it.presentationLinks(inputs.records.values))
                },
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
     * Consumes a retained request and posts or prepares a protected refusal. Ask before contacting the requester.
     * A classified error fixes the code. For silent dismissal use [discardPreview].
     */
    suspend fun rejectPresentation(
        wallet: Wallet,
        request: RejectPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
    ): WalletPresentResult {
        val preview = consumePreviewedAuthorizationRequest(wallet, request.previewHandle) { cached ->
            val detectedCode = (cached as? PreviewedPresentation.Invalid)?.error?.code?.code
            require(detectedCode == null || request.errorCode == null || request.errorCode == detectedCode) {
                "The error code for an invalid presentation request is determined by the wallet"
            }
        }
        val detectedError = (preview as? PreviewedPresentation.Invalid)?.error
        val errorCode = detectedError?.code?.code ?: request.errorCode
            ?: WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED.code
        val event = preview.historyEvent(request.previewHandle).copy(facts = declinedRequest(preview.resolvedAuthorizationRequest).facts)
        wallet.history?.record(event)
        return notifyDecline(wallet.history, event, onEvent) {
            PresentationRequestValidator.requireErrorResponseCanBeSent(preview.resolvedAuthorizationRequest)
            WalletPresentFunctionality2.walletRejectHandling(
                resolvedAuthorizationRequest = preview.resolvedAuthorizationRequest,
                error = errorCode,
                errorDescription = request.errorDescription.takeIf { detectedError == null },
            )
        }
    }

    /**
     * Rejects a presentation by re-resolving [RejectPresentationByRequestUrlRequest.requestUrl].
     * No preview handle or server-side session is required.
     */
    @OptIn(ExperimentalVersionOverloading::class)
    suspend fun rejectPresentationByRequestUrl(
        request: RejectPresentationByRequestUrlRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        clientIdTrustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
        unsignedRequestObjectPolicy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy =
            AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        @IntroducedAt("2") wallet: Wallet? = null,
    ): WalletPresentResult {
        val initial = declinedRequest(null)
        wallet?.history?.record(initial)
        val resolved = resolveAuthorizationRequest({ WalletPresentationFormatRegistry.defaultCapabilities() }, request.requestUrl,
            clientIdTrustConfiguration, expectedRequestObjectAudience, unsignedRequestObjectPolicy)
        val event = initial.copy(facts = declinedRequest(resolved).facts)
        wallet?.history?.record(event)
        return notifyDecline(wallet?.history, event, onEvent) {
            PresentationRequestValidator.requireErrorResponseCanBeSent(resolved)
            WalletPresentFunctionality2.walletRejectHandling(
                resolvedAuthorizationRequest = resolved,
                error = request.errorCode ?: WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED.code,
                errorDescription = request.errorDescription,
            )
        }
    }

    private fun declinedRequest(resolved: ResolvedAuthorizationRequest?) = WalletHistoryEvent(
        type = "Presentation",
        facts = HistoryFacts(HistoryOutcome.Declined, HistoryReason.UserDeclined, relyingParty = resolved.historyParty(),
            requested = resolved?.authorizationRequest?.dcqlQuery.requestedHistoryPaths(),
            notification = HistoryNotification.Unattempted),
    )

    private suspend fun notifyDecline(
        writer: WalletHistoryWriter?, event: WalletHistoryEvent, onEvent: suspend (WalletSessionEvent) -> Unit,
        notify: suspend () -> Result<WalletPresentResult>,
    ): WalletPresentResult {
        onEvent(WalletSessionEvent.presentation_request_parsed)
        writer?.record(event.copy(facts = event.facts.copy(notification = HistoryNotification.Unconfirmed)))
        val result = notify()
        val outcome = result.getOrNull()
        val stage = when {
            outcome?.transmissionSuccess == true -> HistoryNotification.Delivered
            outcome?.getUrl != null || outcome?.formPostHtml != null -> HistoryNotification.PreparedForHost
            else -> HistoryNotification.Unconfirmed
        }
        if (stage != HistoryNotification.Unconfirmed)
            writer?.record(event.copy(facts = event.facts.copy(notification = stage)))
        return result.emitPresentationOutcome(onEvent)
    }

    private fun memoizedSelection(
        select: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>>,
    ): suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>> {
        val selected = mutableMapOf<DcqlQuery, Map<String, List<DcqlMatcher.DcqlMatchResult>>>()
        val selectionMutex = Mutex()
        return { query ->
            selectionMutex.withLock {
                selected[query] ?: select(query).also { selected[query] = it }
            }
        }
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
        retainedEvent: WalletHistoryEvent? = null,
    ): Result<WalletPresentResult> {
        val evidence = history?.let { PresentationHistory(it, resolvedAuthorizationRequest, retainedEvent) }
        evidence?.begin()
        val result = try {
            WalletPresentFunctionality2.walletPresentHandlingWithKey(
                holderKey = keyMaterial.legacyKey,
                holderCrypto2Key = keyMaterial.crypto2Key,
                resolveHolders = { request, matches ->
                    presentationKeys(keyMaterial, requestedDid, request, matches, scaAuthorizer, isolated)
                },
                presentationRequestUrl = presentationRequestUrl,
                selectCredentialsForQuery = memoizedSelection(selectCredentialsForQuery),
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
                evidence = evidence,
            )
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            evidence?.finish(null)
            throw failure
        }
        evidence?.finish(result.getOrNull())
        return result
    }

    internal class InvalidHolderSelection(cause: IllegalArgumentException) : IllegalArgumentException(cause.message, cause)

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

    /**
     * Builds the platform response for a retained request and caller-approved selection without a payment authorizer.
     * The caller returns it through the platform. Use [submitReviewedDcApiPresentation] for a bound review.
     */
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

    /**
     * Builds a platform response from a caller-approved selection and optional payment policy and authorizer.
     * Keep the matching payment revision with the selection. The caller still owns platform delivery.
     */
    suspend fun submitDcApiPresentation(
        wallet: Wallet,
        request: SubmitDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        scaAuthorizer: WalletScaPresentationAuthorizer?,
        paymentConsentPolicy: PaymentConsentPolicy? = null,
    ): DcApiCredentialResponse = submitResolvedDcApiPresentation(
        wallet, request, onEvent, transactionDataTypeRegistry, scaAuthorizer, paymentConsentPolicy, null,
    )

    /** Checks the wallet-issued review under the request lease and returns the response for platform handoff. */
    suspend fun submitReviewedDcApiPresentation(
        wallet: Wallet,
        review: RetainedPresentationReview<SubmitDcApiPresentationRequest>,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        scaAuthorizer: WalletScaPresentationAuthorizer?,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
    ): DcApiCredentialResponse {
        require(review.owner === wallet) { "Review belongs to another wallet instance" }
        return withContext(review.guard) {
            submitResolvedDcApiPresentation(wallet, review.request, onEvent, transactionDataTypeRegistry, scaAuthorizer, null, review)
        }
    }

    private suspend fun submitResolvedDcApiPresentation(
        wallet: Wallet,
        request: SubmitDcApiPresentationRequest,
        onEvent: suspend (WalletSessionEvent) -> Unit,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
        scaAuthorizer: WalletScaPresentationAuthorizer?,
        paymentConsentPolicy: PaymentConsentPolicy?,
        review: RetainedPresentationReview<SubmitDcApiPresentationRequest>?,
    ): DcApiCredentialResponse {
        request.selectedCredentialOptions.requireValidPresentationCredentialSelection()
        return previewedDcApiRequests.usePreparedRetainingOnFailure(wallet.presentationScope, request.requestId) { previewedRequest ->
            if (review != null && previewedRequest.reviewToken !== review.token) throw PresentationReviewChangedException()
            // A failed attempt can retain the preview, but a payment needs a new holder decision.
            if (review?.requiresPaymentApproval == true) previewedRequest.reviewToken = null
            require(request.selectedCredentialOptions.all { it.credentialId in previewedRequest.allowedCredentialIds }) {
                "A selected credential was not offered by the retained Digital Credentials preview"
            }
            val resolvedRequest = previewedRequest.request
            val authorizationRequest = resolvedRequest.authorizationRequest
            selectedTransactions(
                authorizationRequest.transactionData.orEmpty(),
                request.selectedCredentialOptions,
            )
            onEvent(WalletSessionEvent.presentation_request_parsed)

            val inputs = review?.checkedInputs?.invoke() ?: presentationInputs(wallet, requireNotNull(authorizationRequest.dcqlQuery),
                request.selectedCredentialOptions, request.selectedDisclosureOptions, null, request.did)
            val selected = inputs.selected
            val keyMaterial = inputs.key
            val holderKey = requireNotNull(keyMaterial.crypto2Key) { "Digital Credentials requires a crypto2 signing key" }
            val approvedPayment = paymentConsentPolicy?.let { policy ->
                previewedRequest.paymentConsent.confirm(request.paymentConsentRevision, authorizationRequest,
                    selected.matches, request.selectedCredentialOptions, request.selectedDisclosureOptions, keyMaterial, policy,
                    holderDid = inputs.did)
            }
            val selectCredentialsForQuery: suspend (DcqlQuery) -> Map<String, List<DcqlMatcher.DcqlMatchResult>> = {
                onEvent(WalletSessionEvent.presentation_credentials_selected)
                selected.matches
            }

            val holders = wallet.presentationKeys(keyMaterial, request.did, authorizationRequest, selected.matches, scaAuthorizer, inputs.records)
            val evidence = wallet.history?.let {
                PresentationHistory(it, resolvedRequest.authenticatedRequest,
                    previewedRequest.historyEvent.withReview(approvedPayment, it.presentationLinks(inputs.records.values)))
            }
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
                evidence = evidence,
            ).getOrElse { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                evidence?.retryableFailure()
                onEvent(WalletSessionEvent.presentation_failed)
                throw error
            }.also {
                evidence?.preparedForHost()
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
     * Matches the query in [request] against [Wallet.credentialStores] without signing or sending.
     * A single-return query counts the first eligible card. For interactive choice among all cards,
     * start with [previewPresentation] and review the exact selection before consent.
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
        val matched = holderKeyEligibility.firstUnlessMultiple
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
        return withRegistrationValidity(resolvedAuthorizationRequest.client.registrationExpiresAt, recheckStatus = resolvedAuthorizationRequest.client.recheckRegistrationStatus) {
            val authorizationRequest = resolvedAuthorizationRequest.requestWithEffectiveMetadata

            val dcqlQuery = authorizationRequest.dcqlQuery
                ?: throw IllegalArgumentException("AuthorizationRequest has no dcql_query")

            val selectedCredentialOptions = request.resolveSelectedCredentialOptions()
            selectedCredentialOptions.requireValidPresentationCredentialSelection()
            val selectedQueryIds = selectedCredentialOptions.mapTo(mutableSetOf()) { it.queryId }
            require(dcqlQuery.acceptsSelection(selectedQueryIds)) {
                "Selected credential option(s) do not satisfy required presentation credential query constraints"
            }
            selectedTransactions(authorizationRequest.transactionData.orEmpty(), selectedCredentialOptions)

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
            require(dcqlQuery.acceptsSelection(selected.keys)) {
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
                WalletPresentFunctionality2.buildIdToken(resolvedAuthorizationRequest.requestWithEffectiveMetadata, crypto2Key, holders.did)
            } else {
                WalletPresentFunctionality2.buildIdToken(
                    resolvedAuthorizationRequest.requestWithEffectiveMetadata,
                    requireNotNull(keyMaterial.legacyKey),
                    holders.did,
                )
            }
            BuildVpTokenResult(vpToken = vpToken, idToken = idToken)
        }
    }

    /**
     * Posts or prepares caller-supplied tokens after resolving the request again.
     * The caller must independently establish that this fresh resolution still matches the approved
     * proof and destination. Prefer [submitReviewedPresentation] for interactive consent.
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
        val evidence = wallet.history?.let { PresentationHistory(it, resolvedAuthorizationRequest) }
        return withRegistrationValidity(
            resolvedAuthorizationRequest.client.registrationExpiresAt,
            recheckStatus = resolvedAuthorizationRequest.client.recheckRegistrationStatus,
            checkAfter = { it.transmissionSuccess == null },
        ) {
            evidence?.recordResponse(resolvedAuthorizationRequest, request.vpToken)
            WalletPresentFunctionality2.sendAuthorizationResponse(
                authorizationRequest = resolvedAuthorizationRequest.authorizationRequest,
                vpToken = request.vpToken,
                idToken = request.idToken,
                clientMetadata = resolvedAuthorizationRequest.effectiveClientMetadata,
            ).getOrThrow()
        }.also { evidence?.finish(it) }
    }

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
    ): PresentationPreviewHandle {
        val handle = PresentationPreviewHandle(previewedAuthorizationRequests.create(wallet.presentationScope, preview))
        try {
            wallet.history?.record(preview.historyEvent(handle))
        } catch (failure: Throwable) {
            withContext(NonCancellable) { previewedAuthorizationRequests.discard(wallet.presentationScope, handle.value) }
            throw failure
        }
        return handle
    }

    private fun PreviewedPresentation.historyEvent(handle: PresentationPreviewHandle) =
        presentationAttempt(resolvedAuthorizationRequest).copy(id = handle.historyEntryId, time = observedAt)

    internal suspend fun consumePreviewedAuthorizationRequest(
        wallet: Wallet,
        handle: PresentationPreviewHandle,
        validate: (PreviewedPresentation) -> Unit = {},
    ): PreviewedPresentation = previewedAuthorizationRequests.consume(
        walletId = wallet.presentationScope,
        id = handle.value,
        validate = validate,
    )

    /** Dismisses locally and requests cancellation of active work. It cannot recall a post already sent. */
    suspend fun discardPreview(wallet: Wallet, handle: PresentationPreviewHandle) {
        previewedAuthorizationRequests.discard(walletId = wallet.presentationScope, id = handle.value)
    }

    /** Serializes a short local erasure with preview creation and completion. Null means the whole wallet. */
    suspend fun <R : Any> eraseInactiveHistory(wallet: Wallet, entryId: String?, erase: suspend () -> R): R? =
        previewedAuthorizationRequests.whileInactive(wallet.presentationScope, { id, _ ->
            entryId == null || PresentationPreviewHandle(id).historyEntryId == entryId
        }) {
            previewedDcApiRequests.whileInactive(wallet.presentationScope, { _, preview ->
                entryId == null || preview.historyEvent.id == entryId
            }, erase)
        }

    /** Drops all pending requests in this wallet’s presentation scope. */
    suspend fun clearPreviews(wallet: Wallet) {
        previewedAuthorizationRequests.clearWallet(wallet.presentationScope)
        previewedDcApiRequests.clearWallet(wallet.presentationScope)
    }

}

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

private suspend fun resolvePreviewKeyMaterial(
    wallet: Wallet,
    request: PreviewPresentationRequest,
): WalletKeyStoreEntry? =
    request.key?.key?.let { WalletKeyStoreEntry(it.getKeyId(), it, null) }
        ?: wallet.resolveKeyMaterial(request.keyId, setOf(KeyUsage.SIGN))
