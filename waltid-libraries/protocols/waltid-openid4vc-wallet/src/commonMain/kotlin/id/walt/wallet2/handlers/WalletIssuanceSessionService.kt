package id.walt.wallet2.handlers

import id.walt.wallet2.data.HolderDidPolicy
import id.walt.wallet2.history.*

import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.selectJwsAlgorithm
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationFailure
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.errors.ClientStateConflictException
import id.walt.openid4vci.clientauth.ClientAuthenticationMethods
import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE
import id.walt.openid4vci.clientauth.attestation.ClientAttestationSigningAlgorithms
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata
import id.walt.wallet2.walletprovider.WalletProviderAuthenticationException
import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import id.walt.openid4vci.requests.notification.NotificationEvent
import id.walt.wallet2.data.*
import id.walt.wallet2.trust.IssuerNotTrustedException
import id.walt.wallet2.handlers.WalletIssuanceOfferReview.PreparedCredential
import id.walt.wallet2.walletprovider.WalletProviderHttpClient
import id.walt.wallet2.issuance.receiptOrigin
import id.walt.wallet2.walletprovider.WalletUnitRevokedException
import id.waltid.openid4vci.wallet.attestation.ClientAttestationAssembler
import id.waltid.openid4vci.wallet.attestation.ClientAttestationChallengeContext
import id.waltid.openid4vci.wallet.attestation.ClientAttestationHeaders
import id.waltid.openid4vci.wallet.attestation.WalletAttestationChallengeRequestError
import id.waltid.openid4vci.wallet.attestation.WalletAttestationChallengeRequestException
import id.waltid.openid4vci.wallet.authorization.AuthorizationRequestBuilder
import id.waltid.openid4vci.wallet.authorization.AuthorizationResponseParser
import id.waltid.openid4vci.wallet.authorization.PushedAuthorizationRequestExecutor
import id.waltid.openid4vci.wallet.credential.CredentialEncryption
import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import id.waltid.openid4vci.wallet.credential.CredentialRequestBuilder
import id.waltid.openid4vci.wallet.credential.validateCredentialResponse
import id.waltid.openid4vci.wallet.dpop.DPOP_NONCE_HEADER
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import id.waltid.openid4vci.wallet.metadata.IssuerMetadataResolver
import id.waltid.openid4vci.wallet.nonce.NonceRequestError
import id.waltid.openid4vci.wallet.nonce.NonceRequestException
import id.waltid.openid4vci.wallet.oauth.ClientConfiguration
import id.waltid.openid4vci.wallet.oauth.PKCEManager
import id.waltid.openid4vci.wallet.token.DPoPProofFactory
import id.waltid.openid4vci.wallet.token.TokenRequestBuilder
import id.waltid.openid4vci.wallet.token.TokenRequestException
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

private val log = KotlinLogging.logger {}
private val crypto2Runtime = CryptoRuntime(defaultSoftwareKeyProviders())

/**
 * Stateful OpenID4VCI 1.0 engine shared by pre-authorized and authorization-code grants.
 *
 * Protocol secrets stay behind the engine. Public handles contain review data and callback state,
 * while transitions are validated against an authoritative single-use record. A configured
 * [WalletIssuanceSessionStore] can retain active sessions and pending deliveries across restarts.
 * Protect its contents and check the latest delivery listing for progress that remains in memory.
 *
 * @constructor Create a wallet-bound engine. Share `runtimeState` across callers coordinating the same wallet.
 * If you also pass `sessionStore`, it must be the same instance held by that state.
 * @param clientAttestation supplies client authentication lazily so local recovery can run before onboarding.
 * @param canSignNotification whether the DPoP sender key can sign without prompting the holder.
 * @param canDelegateKeyAttestation reports whether a selected proof key could use a Wallet Provider unit.
 * The review then asks for the unit's wallet client ID before the issuer-specific decision runs.
 * @param metadataTrustResolver verifies signed issuer metadata. Apply the app's unsigned metadata policy at review.
 * @param onEvent receives progress. Reconcile saved IDs and pending deliveries from the returned outcome.
 * @param httpClient caller-owned transport. Close it after all engines using it finish.
 * @param sessionPolicy sets the review and browser callback deadlines.
 * @param now clock used for expiry and deferred polling.
 * @param checkKeyPolicy validates any retained signing restriction against the current key.
 * @param developmentHttpOrigins exact test origins allowed to use HTTP. Empty requires HTTPS. Null leaves transport policy to the caller.
 */
@OptIn(WalletIssuanceIntegrationApi::class)
class WalletIssuanceSessionService(
    private val wallet: Wallet,
    clientAttestation: () -> ClientAttestationAssembler?,
    private val metadataTrustResolver: CredentialIssuerMetadataTrustResolver? = null,
    private val onEvent: suspend (WalletSessionEvent) -> Unit = {},
    sessionStore: WalletIssuanceSessionStore? = null,
    httpClient: HttpClient? = null,
    private val sessionPolicy: WalletIssuanceSessionPolicy = WalletIssuanceSessionPolicy(),
    private val now: () -> Instant = { Clock.System.now() },
    runtimeState: WalletIssuanceSessionState?,
    /** Checks the host's retained restriction against the current key. Must reject unknown policies. */
    private val checkKeyPolicy: (suspend (keyId: String, policy: String) -> Unit)? = null,
    /** Mobile hosts pass an empty set for HTTPS only. Null preserves transport selection for server wallets. */
    developmentHttpOrigins: Set<String>? = null,
    /** Request a wallet client ID for attested targets when an issuer-specific decision can delegate to a unit. */
    private val canDelegateKeyAttestation: () -> Boolean = { false },
    internal val canSignNotification: suspend (keyId: String) -> Boolean = { true },
) : AutoCloseable {
    /** Shares the supplied runtime with other engines for this wallet. A null state creates a private runtime. */
    constructor(
        wallet: Wallet,
        attestationAssembler: ClientAttestationAssembler? = null,
        metadataTrustResolver: CredentialIssuerMetadataTrustResolver? = null,
        onEvent: suspend (WalletSessionEvent) -> Unit = {},
        sessionStore: WalletIssuanceSessionStore? = null,
        httpClient: HttpClient? = null,
        sessionPolicy: WalletIssuanceSessionPolicy = WalletIssuanceSessionPolicy(),
        now: () -> Instant = { Clock.System.now() },
        runtimeState: WalletIssuanceSessionState?,
    ) : this(wallet, { attestationAssembler }, metadataTrustResolver, onEvent, sessionStore, httpClient, sessionPolicy, now, runtimeState)

    /** Creates an engine with a private runtime. Pass the same protected store on reopen to recover persisted work. */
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

    private val attestationAssembler by lazy(clientAttestation)
    private val runtime = (runtimeState ?: WalletIssuanceSessionState(wallet.id, sessionStore)).also {
        require(sessionStore == null || sessionStore === it.store) { "Conflicting issuance stores" }
    }
    private val sessionStore = runtime.store
    private val resultStore = runtime.store?.takeIf { runtime.retainResults }

    /**
     * Reads the original grant result and the latest result of each separately resumed delivery.
     * Results expire 24 hours after their last update. An empty list can mean no recorded attempt,
     * expiry or disabled retention. Reading never invokes the issuer or replays a local save.
     */
    suspend fun recentResults(sessionId: String): List<WalletIssuanceReceipt> {
        ensureOpen()
        val records = resultStore?.list() ?: return emptyList()
        val cutoff = nowEpochMilliseconds() - receiptLifetime.inWholeMilliseconds
        val deliveries = records.filter {
            it.sessionId == sessionId && it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL
        }.associateBy { it.id }
        val results = mutableListOf<WalletIssuanceReceipt>()
        for (record in records) {
            if (record.kind != WalletIssuanceSessionRecordKind.RESULT) continue
            if (record.updatedAtEpochMilliseconds <= cutoff) {
                runtime.compareAndSet(record, null)
            } else if (record.sessionId == sessionId) {
                results += reconcileLocalWrite(record, deliveries)
            }
        }
        return results.sortedBy { it.deliveryId }
    }

    // A store can commit and then throw, or the process can stop before the ID checkpoint.
    private suspend fun reconcileLocalWrite(
        record: WalletIssuanceSessionRecord,
        deliveries: Map<String, WalletIssuanceSessionRecord>,
        finish: Boolean = false,
    ): WalletIssuanceReceipt {
        val checkpoint = json.decodeFromString<StoredIssuanceResult>(record.payload)
        val receipt = checkpoint.receipt
        val id = checkpoint.writing ?: return receipt
        val delivery = deliveries[deferredRecordId(id)] ?: return receipt
        val content = json.decodePersistedDeferred(delivery).content as? PersistedDeferredContent.Received ?: return receipt
        val saved = receipt.storedCredentialIds.toMutableSet()
        // A conflicting card prevents retry, but must not prevent explicit abandonment.
        val committed = wallet.issuanceDelivery(record.sessionId)?.committedIds(id).orEmpty()
        for (entry in content.credentials) if (alreadyStored(entry, committed, requireMatch = !finish)) saved += entry.id
        val result = receipt.copy(storedCredentialIds = saved.toList())
        if (finish || result != receipt) {
            val updated = StoredIssuanceResult(result, id.takeUnless { finish })
            // Readback must neither extend retention nor overwrite a newer owner's result.
            check(resultStore?.get(delivery.id) == delivery) { "Delivery changed during recovery" }
            check(runtime.compareAndSet(record, record.copy(payload = json.encodeToString(updated)))) {
                "Issuance result changed during recovery"
            }
        }
        return result
    }

    // Freeze the previous operation's known IDs before discarding its evidence or writing under a new owner.
    private suspend fun finishLocalWrite(id: String, delivery: WalletIssuanceSessionRecord): Set<String> {
        val store = resultStore ?: return emptySet()
        val saved = mutableSetOf<String>()
        val cutoff = nowEpochMilliseconds() - receiptLifetime.inWholeMilliseconds
        for (owner in listOf(null, id)) {
            val record = store.get(resultRecordId(delivery.sessionId, owner)) ?: continue
            if (record.updatedAtEpochMilliseconds > cutoff) {
                saved += reconcileLocalWrite(record, mapOf(delivery.id to delivery), finish = true).storedCredentialIds
            }
        }
        return saved
    }

    private suspend fun alreadyStored(expected: StoredCredential, committed: Set<String>, requireMatch: Boolean = true): Boolean {
        // A confirmed delivery remains successful even if the holder deleted the credential.
        if (expected.id in committed) return true
        val found = wallet.findCredential(expected.id) ?: return false
        val matches = found.boundContent() == expected.boundContent()
        check(matches || !requireMatch) { "Stored credential differs from this delivery" }
        return matches
    }

    init {
        require(runtime.walletId == wallet.id) { "Issuance state belongs to a different wallet" }
        require(sessionPolicy.reviewTtl > Duration.ZERO) { "reviewTtl must be positive" }
        require(sessionPolicy.authorizationCallbackTtl > Duration.ZERO) {
            "authorizationCallbackTtl must be positive"
        }
    }

    private val endpoints = developmentHttpOrigins?.let(::IssuanceEndpointPolicy)
    private val ownedFetcher = if (httpClient == null) newIssuanceFetcher() else null
    private val baseClient = httpClient ?: requireNotNull(ownedFetcher).httpClient
    private val httpClient = endpoints?.client(baseClient) ?: baseClient

    /** Releases the transport created by this service. Persisted continuations can be reopened by another wallet. */
    override fun close() {
        if (httpClient !== baseClient) httpClient.close()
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
    ): WalletIssuanceSession = startSession(request.offerRequest(), preferredLocales, request.clientId, request.redirectUri.registeredRedirect(request.rawRedirectUri)).public

    /** Starts the same retained session and also exposes the issuer's batch capability. */
    suspend fun startBatch(
        request: WalletIssuanceSessionRequest,
        preferredLocales: List<String> = emptyList(),
    ): WalletIssuanceBatchSession = startSession(request.offerRequest(), preferredLocales, request.clientId, request.redirectUri.registeredRedirect(request.rawRedirectUri)).toBatchSession()

    /** Resolves the offer without requiring a browser registration or a pre-authorized client identity. */
    suspend fun startBatch(
        request: WalletIssuanceOfferRequest,
        preferredLocales: List<String> = emptyList(),
    ): WalletIssuanceBatchSession = startSession(request, preferredLocales, null, null).toBatchSession()

    /** Resolves the selected authorization server and effective client identification before acceptance. */
    suspend fun startOffer(
        request: WalletIssuanceOfferRequest,
        preferredLocales: List<String> = emptyList(),
    ): WalletIssuanceOfferReview = startSession(request, preferredLocales, null, null).review()

    private fun ActiveSession.review() = toOfferReview(
        attestationAssembler != null,
        canDelegateKeyAttestation() || wallet.attachedKeyAttestationProvider() is WalletProviderHttpClient,
        optInHolderDids,
    )

    /** Returns the retained offer while it still awaits the holder's acceptance. */
    suspend fun reviewBatch(sessionId: String): WalletIssuanceBatchSession? = reviewOffer(sessionId)?.session

    /** Reopens the offer and evaluates client identification using this wallet's configured authentication. */
    suspend fun reviewOffer(sessionId: String): WalletIssuanceOfferReview? =
        (readOfferState(sessionId) as? IssuanceOfferState.AwaitingConsent)?.review

    /** Distinguishes an ended session from a callback or a grant another runtime still owns. */
    suspend fun offerState(sessionId: String): IssuanceOfferState = try {
        readOfferState(sessionId)
    } catch (_: IssuanceOutcomeUncertainException) {
        IssuanceOfferState.InProgress
    }

    private suspend fun readOfferState(sessionId: String): IssuanceOfferState {
        val active = try {
            loadActive(sessionId)
        } catch (error: IssuanceStageException) {
            if (error.code == WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN) throw IssuanceOutcomeUncertainException()
            throw error
        } ?: return IssuanceOfferState.Ended
        return mutex.withLock {
            if (sessions[sessionId] !== active) return@withLock IssuanceOfferState.InProgress
            when (active.state) {
                SessionState.AWAITING_DELIVERY -> {
                    // A discarded save or a stop between save and claim requires a new offer.
                    val id = checkNotNull(active.pendingProof?.afterDelivery)
                    val local = deferred[id]?.let { !it.persistable || sessionStore == null } == true
                    if (id in pollingDeferred || local || sessionStore?.get(deferredRecordId(id)) != null)
                        return@withLock IssuanceOfferState.InProgress
                    val record = active.persistedSnapshot
                    if (record == null) sessions.remove(sessionId)
                    else if (!removeUnchangedRecord(record)) return@withLock IssuanceOfferState.InProgress
                    IssuanceOfferState.Ended
                }
                SessionState.PROCESSING -> throw IssuanceOutcomeUncertainException()
                SessionState.AWAITING_ACCEPTANCE -> IssuanceOfferState.AwaitingConsent(active.review())
                else -> IssuanceOfferState.InProgress
            }
        }
    }

    /** Restores display context without consuming approval or making the offer acceptable again. */
    suspend fun pendingSigning(sessionId: String): WalletIssuanceSigningReview? {
        val active = loadActive(sessionId) ?: return null
        return mutex.withLock {
            if (sessions[sessionId] !== active || active.state != SessionState.AWAITING_SIGNATURE) return@withLock null
            val proof = requireNotNull(active.pendingProof)
            WalletIssuanceSigningReview(active.toBatchSession(), active.remainingTargets(proof.token).map {
                PendingIssuanceTarget(it.target, it.selection.bindings.size)
            })
        }
    }

    private val history get() = wallet.history

    private suspend fun startSession(
        request: WalletIssuanceOfferRequest,
        preferredLocales: List<String>,
        clientId: String?,
        redirectUri: String?,
    ): ActiveSession {
        parseManualClientAttestationHeaders(request.tokenRequestHeaders)
        ensureOpen()
        val sessionId = Uuid.random().toString()
        history?.beginIssuance(sessionId)
        val (keyMaterial, resolved) = try {
            val material = resolveIssuanceKeyMaterial(request.key, request.keyId)
            checkPolicy(material.keyId, request.requiredKeyPolicy)
            material to request.resolveSessionOffer(httpClient, metadataTrustResolver, preferredLocales, endpoints)
        } catch (error: CancellationException) { throw error } catch (error: Exception) {
            history?.advanceIssuance(sessionId) { facts, links ->
                facts.copy(outcome = HistoryOutcome.Failed, reason = HistoryReason.ProtocolFailure) to links
            }
            throw error
        }
        val publicSession = WalletIssuanceSession(
            id = sessionId,
            offer = resolved.toPreview(preferredLocales),
        )
        history?.recordOffer(sessionId, publicSession.offer)
        val selectedKeyId = request.keyId ?: if (request.key == null) {
            keyMaterial.keyId.takeIf { it.isNotBlank() }
                ?: wallet.defaultKeyId
                ?: wallet.listAllKeys().firstOrNull()?.keyId
        } else {
            keyMaterial.keyId.takeIf { it.isNotBlank() }
        }
        val active = ActiveSession(
            requiresReceiptTrust = wallet.receiptTrust != null,
            requiresKeyAttestationResolver = wallet.hasKeyAttestationResolver(),
            public = publicSession,
            request = if (optInHolderDids || request.did != null) request else request.copy(did = wallet.defaultDid()),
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
        prepareCredentials: (suspend (WalletIssuanceBatchSession, List<WalletCredentialSelection>?) -> List<WalletCredentialSelection>?)?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceAuthorization = beginAuthorization(sessionId, null, prepareCredentials, onCredentialsAccepted)

    /** Starts authorization and keeps the original review alongside the resolved holders. */
    @WalletIssuanceIntegrationApi
    suspend fun beginAuthorization(
        sessionId: String,
        reviewedSelections: List<ReviewedCredentialSelection>?,
        prepareCredentials: (suspend (WalletIssuanceBatchSession, List<WalletCredentialSelection>?) -> List<WalletCredentialSelection>?)?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceAuthorization = beginAuthorization(sessionId, null, adaptPreparation(prepareCredentials), onCredentialsAccepted, reviewedSelections = reviewedSelections)

    /** Binds the exact registered redirect and client at the accepted browser grant. */
    suspend fun beginAuthorization(
        sessionId: String,
        registration: ClientConfiguration?,
        prepareCredentials: (suspend (WalletIssuanceOfferReview) -> List<PreparedCredential>?)?,
        onCredentialsAccepted: () -> Unit,
        dedicatedAuthorizationServer: String? = null,
        reviewedSelections: List<ReviewedCredentialSelection>? = null,
    ): WalletIssuanceAuthorization {
        val active = beginTransition(sessionId, SessionState.AWAITING_ACCEPTANCE, WalletIssuanceGrant.AUTHORIZATION_CODE)
            ?: throw ClientStateConflictException("Issuance session is not awaiting browser acceptance")
        try {
            val client = registration ?: active.clientConfiguration()
            val redirect = client.primaryRedirectUri
            AuthorizationResponseParser.validateRedirectUri(redirect)
            endpoints?.checkAuthorizationQuery(requireNotNull(active.resolved.authorizationServerMetadata.authorizationEndpoint))
            val server = active.resolved.authorizationServerMetadata
            require(dedicatedAuthorizationServer == null ||
                (registration != null && dedicatedAuthorizationServer == server.issuer)) {
                "The redirect must be registered for the selected authorization server"
            }
            require(dedicatedAuthorizationServer != null || server.authorizationResponseIssParameterSupported != false) {
                "A dedicated redirect is required when the authorization server does not support issuer identification"
            }
            active.dedicatedAuthorizationServer = dedicatedAuthorizationServer
            check(active.clientId == null || active.clientId == client.clientId) { "Issuance client changed" }
            check(active.redirectUri == null || active.redirectUri == redirect) { "Issuance redirect changed" }
            active.clientId = client.clientId
            active.redirectUri = redirect
            val reviewedIds = reviewedSelections?.map { it.configurationId }
                ?: active.selections?.map { it.selection.credentialConfigurationId }
            if (reviewedIds != null) active.requireBrowserSelection(reviewedIds)
            recordReview(active, reviewedSelections, prepareCredentials != null)
            val prepared = active.prepareSelections(prepareCredentials)
            // Legacy callbacks may reveal their IDs only after preparation.
            active.requireBrowserSelection(prepared?.map { it.selection.credentialConfigurationId }
                ?: reviewedIds ?: active.resolved.offeredCredentials.map { it.credentialConfigurationId })
            acceptSelections(active, prepared)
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
            if (optInHolderDids && (error is InvalidIssuanceHolder || error is IssuanceBindingException)) {
                rollbackAuthorizationStart(active)
            } else removeSession(sessionId)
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
        prepareCredentials: (suspend (WalletIssuanceBatchSession, List<WalletCredentialSelection>?) -> List<WalletCredentialSelection>?)?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceOutcome = continuePreAuthorized(sessionId, transactionCode, null, prepareCredentials, onCredentialsAccepted)

    /** Accepts a review alongside the prepared holders, so a retry can reuse the same keys. */
    @WalletIssuanceIntegrationApi
    suspend fun continuePreAuthorized(
        sessionId: String,
        transactionCode: String?,
        reviewedSelections: List<ReviewedCredentialSelection>?,
        prepareCredentials: (suspend (WalletIssuanceBatchSession, List<WalletCredentialSelection>?) -> List<WalletCredentialSelection>?)?,
        onCredentialsAccepted: () -> Unit,
    ): WalletIssuanceOutcome = continuePreAuthorized(sessionId, transactionCode, null, adaptPreparation(prepareCredentials), onCredentialsAccepted, reviewedSelections = reviewedSelections)

    /** Accepts a pre-authorized grant with the registered client when the server requires one. */
    suspend fun continuePreAuthorized(
        sessionId: String,
        transactionCode: String?,
        clientId: String?,
        prepareCredentials: (suspend (WalletIssuanceOfferReview) -> List<PreparedCredential>?)?,
        onCredentialsAccepted: () -> Unit,
        reviewedSelections: List<ReviewedCredentialSelection>? = null,
    ): WalletIssuanceOutcome {
        val active = try {
            beginTransition(sessionId, SessionState.AWAITING_ACCEPTANCE, WalletIssuanceGrant.PRE_AUTHORIZED_CODE)
        } catch (error: CancellationException) {
            throw error
        } catch (_: IssuanceSessionStorageException) {
            return failed(sessionId, WalletIssuanceErrorCode.STORAGE, retry = IssuanceRetry.OFFER)
        } catch (error: IssuanceStageException) {
            return failed(sessionId, error.code, message = error.publicMessage)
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
        if (active.tokenRequiresClientId(attestationAssembler != null) && effectiveClientId == null) {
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
        val provider = try {
            acceptSelections(active, active.prepareSelections(prepareCredentials))
                .also { onCredentialsAccepted() }
        } catch (error: CancellationException) {
            withContext(NonCancellable) { restoreOffer(active) }
            throw error
        } catch (_: WalletProviderRequiredException) {
            return restoreOfferAfterFailure(active, WalletIssuanceErrorCode.INVALID_INPUT, WALLET_PROVIDER_REQUIRED_RECOVERY)
        } catch (error: IllegalArgumentException) {
            val binding = (error as? IssuanceBindingException)?.takeIf { optInHolderDids }
            return restoreOfferAfterFailure(active, WalletIssuanceErrorCode.INVALID_INPUT, binding?.message,
                bindingFailure = binding?.bindingFailure)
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
        return complete(active, provider, retryTokenRejection = requirement != null) {
            tokenForPreAuthorized(active, grant.preAuthorizedCode, effectiveTransactionCode, it)
        }
    }

    /** Only a matching browser reply can claim this session. Invalid replies leave it available. */
    suspend fun continueAuthorization(callback: WalletIssuanceAuthorizationCallback): WalletIssuanceOutcome {
        val (active, response) = try {
            claim(callback.sessionId, SessionState.AWAITING_CALLBACK) { it.validateCallback(callback.callbackUri) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: IssuanceStageException) {
            return failed(callback.sessionId, error.code, message = error.publicMessage)
        } catch (error: Exception) {
            log.error { "Could not load issuance session for authorization callback (${error::class.simpleName})" }
            return failed(callback.sessionId, WalletIssuanceErrorCode.STORAGE)
        } ?: return invalidSession(callback.sessionId)
        val code = response.getOrElse { error ->
            if (error is AuthorizationResponseParser.AuthorizationErrorException && error.authError.error == "access_denied") {
                removeSession(callback.sessionId)
                return WalletIssuanceOutcome.Cancelled(callback.sessionId)
            }
            return failAndRemove(active, WalletIssuanceErrorCode.AUTHORIZATION_FAILED)
        }
        return complete(active) {
            tokenForAuthorizationCode(active, code, requireNotNull(active.authorization).pkce.codeVerifier, it)
        }
    }

    private fun ActiveSession.validateCallback(uri: String): Result<String> {
        val expected = authorization?.public ?: throw IssuanceStageException(WalletIssuanceErrorCode.INVALID_SESSION)
        val server = resolved.authorizationServerMetadata
        return try {
            Result.success(AuthorizationResponseParser.parseAuthorizationResponse(
                redirectUri = uri,
                expectedState = expected.state,
                expectedRedirectUri = expected.redirectUri,
                expectedIssuer = server.issuer,
                requireIssuer = dedicatedAuthorizationServer != server.issuer || server.authorizationResponseIssParameterSupported == true,
            ).code)
        } catch (error: AuthorizationResponseParser.AuthorizationErrorException) {
            // A matching denial or error consumes the callback just like a success.
            Result.failure(error)
        } catch (_: IllegalArgumentException) {
            throw IssuanceStageException(WalletIssuanceErrorCode.INVALID_CALLBACK)
        }
    }

    /** Approves an already exchanged grant using the accepted targets and their original holder keys. */
    suspend fun retrySigning(sessionId: String): WalletIssuanceOutcome {
        val active = try {
            beginTransition(sessionId, SessionState.AWAITING_SIGNATURE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IssuanceSessionStorageException) {
            return failed(sessionId, WalletIssuanceErrorCode.STORAGE, retry = IssuanceRetry.SIGNING,
                message = "Could not read the issuance session. Try approving signing again.")
        } catch (error: IssuanceStageException) {
            return failed(sessionId, error.code, message = error.publicMessage)
        } catch (_: Exception) {
            return failed(sessionId, WalletIssuanceErrorCode.STORAGE)
        } ?: return invalidSession(sessionId)
        return complete(active)
    }

    /** Declines only signing, even after the approval expired or the original key became unavailable. */
    suspend fun declineSigning(sessionId: String): WalletIssuanceOutcome =
        cancelDecision(sessionId) { it == null || it == SessionState.AWAITING_SIGNATURE }

    /** Cancels only a pending offer or browser handoff. Retained deliveries remain available. */
    suspend fun cancelOffer(sessionId: String): WalletIssuanceOutcome =
        cancelDecision(sessionId) { it == SessionState.AWAITING_ACCEPTANCE || it == SessionState.AWAITING_CALLBACK }

    private suspend fun cancelDecision(
        sessionId: String,
        accepts: (SessionState?) -> Boolean,
    ): WalletIssuanceOutcome = try {
        mutex.withLock {
            val cached = sessions[sessionId]
            val record = sessionStore?.get(activeRecordId(sessionId))
            val state = when {
                cached != null && (!cached.persistable || sessionStore == null || cached.persistedSnapshot == record) -> cached.state
                record != null -> record.pendingActive()?.state ?: SessionState.PROCESSING
                else -> null
            }
            if (!accepts(state)) return@withLock invalidSession(sessionId)
            if (record != null && !removeUnchangedRecord(record)) return@withLock invalidSession(sessionId)
            sessions.remove(sessionId)
            WalletIssuanceOutcome.Cancelled(sessionId)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        failed(sessionId, WalletIssuanceErrorCode.STORAGE, message = "Could not save the issuance decision. Try again.")
    }

    /**
     * Cancels all idle work for this session, including deferred replies and unsaved credentials.
     * Use [cancelOffer] for a pending decision and [discardDeferred] to abandon a specific delivery.
     */
    suspend fun cancel(sessionId: String): WalletIssuanceOutcome {
        val active = try {
            loadActive(sessionId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IssuanceStageException) {
            return failed(sessionId, error.code, message = error.publicMessage)
        } catch (error: Exception) {
            log.error { "Could not load issuance session for cancellation (${error::class.simpleName})" }
            return failed(sessionId, WalletIssuanceErrorCode.STORAGE)
        }
        return try {
            mutex.withLock {
                val persisted = sessionStore?.list().orEmpty().filter { it.sessionId == sessionId }
                val deferredIds = deferred.values.filter { it.sessionId == sessionId }.map { it.public.id } +
                    persisted.filter { it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL }
                        .map { json.decodePersistedDeferred(it).public.id }
                if (active?.state == SessionState.PROCESSING || deferredIds.any { it in pollingDeferred } ||
                    persisted.any { it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION &&
                        it.pendingActive() == null } ||
                    persisted.any { it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL &&
                        json.decodePersistedDeferred(it).claimed }) {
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
        }.also { if (it is WalletIssuanceOutcome.Cancelled) history?.issuanceResult(it) }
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
                        runCatching { it.pendingActive() == null }.getOrDefault(false) }) {
                        "Cannot clear an issuance session with an unresolved operation"
                    }
                    check(close || records.none { it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL &&
                        // Unreadable records cannot be resumed, but wallet deletion must still remove them.
                        runCatching { json.decodePersistedDeferred(it) }
                            .getOrNull()?.claimed == true }) {
                        "Cannot clear an issuance continuation with an unresolved operation"
                    }
                    records.forEach { record ->
                        check(removeUnchangedRecord(record)) { "Issuance continuation changed while clearing" }
                    }
                }
                runtime.authorizationBindings.clearLocal()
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

    /**
     * Lists outstanding work without polling. Match the owner by wallet and offer session. Check
     * [WalletIssuanceContinuation.retention] before closing the wallet. A failed checkpoint can leave
     * the latest reply available only to this runtime. A custom store controls its own durability.
     */
    suspend fun listIssuanceContinuations(): List<WalletIssuanceContinuation> {
        val results = linkedMapOf<String, WalletIssuanceContinuation>()
        val persistedRecords = sessionStore?.list().orEmpty().associateBy { it.id }
        persistedRecords.values
            .filter { it.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL }
            .forEach { record ->
                val persisted = json.decodePersistedDeferred(record)
                require(record.id == deferredRecordId(persisted.public.id) && record.sessionId == persisted.sessionId) {
                    "Stored deferred credential binding is invalid"
                }
                results[persisted.public.id] = persisted.public.withPresentation(
                    sessionId = persisted.sessionId, checkpointed = true,
                    remote = persisted.content !is PersistedDeferredContent.Received,
                    claimed = persisted.claimed,
                    metadata = when (val content = persisted.content) {
                        PersistedDeferredContent.Polling -> null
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
                    sessionId = record.sessionId, checkpointed = record.checkpointed,
                    remote = record.content !is DeferredContent.Received,
                    claimed = record.claimed,
                    metadata = when (val content = record.content) {
                        DeferredContent.Polling -> null
                        is DeferredContent.Remote -> content.request.metadata?.displayMetadata()
                        is DeferredContent.Received -> content.credentials.commonDisplayMetadata()
                    },
                )
            }
        }
        return results.values.toList()
    }

    private fun WalletIssuanceContinuation.withPresentation(
        sessionId: String, checkpointed: Boolean, remote: Boolean, claimed: Boolean, metadata: JsonObject?,
    ) = copy(
        retention = WalletIssuanceContinuation.Retention(sessionId.takeUnless { it == id }, checkpointed),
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
     * A migration save may continue unrequested datasets under the original approval while it is valid.
     * Retrying a local write can send an authenticated issuer notification. An early poll preserves
     * any newly required receipt verification and returns the remaining wait without contacting the issuer.
     */
    suspend fun resumeDeferred(deferredCredentialId: String): WalletIssuanceOutcome =
        resumeDeferred(deferredCredentialId, beforeCredentialsStored = {}, onCredentialStored = {})

    /**
     * Permanently drops one idle delivery, including any unsaved credential. An absent ID is a no-op.
     * Stored credentials survive. Refuses an in-flight claim or a concurrent change.
     */
    suspend fun discardDeferred(deferredCredentialId: String) {
        var saved = emptyList<StoredCredential>()
        val record = sessionStore?.get(deferredRecordId(deferredCredentialId))
        if (record != null) {
            val retained = json.decodePersistedDeferred(record)
            check(record.kind == WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL &&
                retained.public.id == deferredCredentialId && retained.sessionId == record.sessionId && !retained.claimed
            ) { "Delivery is in progress, uncertain or invalid" }
            if (retained.content is PersistedDeferredContent.Received) {
                val ids = finishLocalWrite(deferredCredentialId, record)
                if (history != null) saved = retained.content.credentials.filter { alreadyStored(it, ids, requireMatch = false) }
            }
        }
        val sessionId = mutex.withLock {
            check(!runtime.closed && deferredCredentialId !in pollingDeferred) { "Delivery unavailable or in progress" }
            check(deferred[deferredCredentialId]?.claimed != true) { "Delivery is in progress or uncertain" }
            if (record != null) check(removeUnchangedRecord(record)) { "Delivery changed before removal" }
            else check(sessionStore?.get(deferredRecordId(deferredCredentialId)) == null) { "Delivery changed before removal" }
            deferred.remove(deferredCredentialId)?.sessionId ?: record?.sessionId
        }
        if (sessionId != null) history?.issuanceResult(WalletIssuanceOutcome.Cancelled(sessionId), deferredCredentialId, saved)
    }

    /** Resumes retained work with callbacks for newly committed credentials. */
    suspend fun resumeDeferred(
        deferredCredentialId: String,
        beforeCredentialsStored: suspend (Int) -> Unit = {},
        onCredentialStored: suspend (StoredCredential) -> Unit = {},
    ): WalletIssuanceOutcome {
        if (!mutex.withLock { !runtime.closed && pollingDeferred.add(deferredCredentialId) }) return invalidSession(sessionId = "")
        try {
            val copies = mutableListOf<StoredCredential>()
            var notification: HistoryNotification? = null
            val result = resumeDeferredClaimed(deferredCredentialId, beforeCredentialsStored, onCredentialStored, copies = copies) {
                notification = it
            }
            val outcome = if (result is WalletIssuanceOutcome.Stored) continueAfterDelivery(deferredCredentialId, result, copies) else result
            history?.issuanceResult(outcome, deferredCredentialId, copies, notification)
            return outcome
        } finally {
            withContext(NonCancellable) { mutex.withLock { pollingDeferred.remove(deferredCredentialId) } }
        }
    }

    private suspend fun continueAfterDelivery(
        deferredCredentialId: String,
        saved: WalletIssuanceOutcome.Stored,
        copies: MutableList<StoredCredential>,
    ): WalletIssuanceOutcome {
        val active = try {
            if (wallet.issuanceDelivery(saved.sessionId) == null) null
            else claim(saved.sessionId, SessionState.AWAITING_DELIVERY) { session ->
                session.pendingProof?.afterDelivery?.takeIf { it == deferredCredentialId }
            }?.first
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IssuanceStageException) {
            return failed(saved.sessionId, error.code, saved.credentialIds, storedTargets = saved.storedTargets, message = error.publicMessage)
        } catch (_: Exception) {
            return failed(saved.sessionId, WalletIssuanceErrorCode.STORAGE, saved.credentialIds, storedTargets = saved.storedTargets)
        }
        if (active != null) return completeIssuance(copies, active, saved = saved)
        emitEvent(WalletSessionEvent.issuance_completed)
        return saved
    }

    private suspend fun resumeDeferredClaimed(
        id: String,
        beforeCredentialsStored: suspend (Int) -> Unit,
        onCredentialStored: suspend (StoredCredential) -> Unit,
        grant: IssuanceProgress? = null,
        copies: MutableList<StoredCredential>? = null,
        onNotification: (HistoryNotification) -> Unit = {},
    ): WalletIssuanceOutcome {
        var record = try {
            loadDeferred(id)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.error { "Could not load issuance continuation (${error::class.simpleName})" }
            return failed(sessionId = "", code = WalletIssuanceErrorCode.STORAGE)
        } ?: return invalidSession(sessionId = "")
        fun targets(ids: List<String>): Map<String, CredentialIssuanceTarget> {
            val configuration = record.public.credentialConfigurationId ?: return emptyMap()
            val target = CredentialIssuanceTarget(configuration, record.public.credentialIdentifier)
            return ids.associateWith { target }
        }
        // Observing another writer must never enter cleanup that can release its claim.
        val policy = wallet.receiptTrust
        if (record.claimed || (record.requiresReceiptTrust && policy == null)) {
            val received = record.content as? DeferredContent.Received
            val committedIds = try {
                val committed = wallet.issuanceDelivery(record.sessionId)?.committedIds(id).orEmpty()
                received?.credentials.orEmpty().filter { alreadyStored(it, committed) }.map { it.id }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return failed(record.sessionId, WalletIssuanceErrorCode.STORAGE, deferredCredentials = listOf(record.public))
            }
            val code = when {
                !record.claimed -> WalletIssuanceErrorCode.INVALID_INPUT
                received == null -> WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN
                else -> WalletIssuanceErrorCode.STORAGE_OUTCOME_UNCERTAIN
            }
            return failed(record.sessionId, code, committedIds, listOf(record.public),
                message = MISSING_RECEIPT_TRUST.takeUnless { record.claimed }, storedTargets = targets(committedIds))
        }
        val addedTrust = policy != null && !record.requiresReceiptTrust
        if (addedTrust) record = record.copy(requiresReceiptTrust = true, checkpointed = false)
        val progress = grant ?: resultStore?.let {
            IssuanceProgress(runtime, record.sessionId, id, ::nowEpochMilliseconds, pending = listOf(id))
        }
        val storedIds = mutableListOf<String>()
        var stage = WalletIssuanceErrorCode.NETWORK
        var terminalDenial = false
        var collectionReceipt: WalletIssuanceSessionRecord? = null
        suspend fun releasePoll(result: IssuanceReceiptStatus) {
            // Another runtime can claim the durable successor immediately. Only replace our own receipt.
            retainDeferred(record)
            progress?.releaseCollection(requireNotNull(collectionReceipt), result)
        }
        suspend fun rejectIssuer(error: IssuerNotTrustedException, notification: IssuerNotificationTarget? = null): WalletIssuanceOutcome.Failed {
            // Only the owner of the consumed delivery may record a refusal or notify the issuer.
            stage = WalletIssuanceErrorCode.STORAGE
            removeDeferred(record)
            progress?.answered()
            val reason = error.errorCode()
            val code = progress?.failure(reason) ?: reason
            if (notification != null) deliverCredentialNotification(httpClient, notification, NotificationEvent.CREDENTIAL_FAILURE)
            return failed(record.sessionId, code, storedIds, storedTargets = targets(storedIds))
        }
        return try {
            val remote = record.content as? DeferredContent.Remote
            if (remote != null) {
                val request = remote.request
                // The host can withdraw a development origin between opens. Leave blocked work unclaimed.
                if (endpoints?.allows(request.endpoint) == false ||
                    request.credentialIssuer?.let { endpoints?.allows(it) } == false
                ) return failed(record.sessionId, WalletIssuanceErrorCode.INVALID_INPUT, deferredCredentials = listOf(record.public))
                val current = nowEpochMilliseconds()
                if (current < request.nextPollAtEpochMilliseconds) {
                    // A later reopen must still enforce the policy even when this call cannot poll yet.
                    if (addedTrust) retainDeferred(record)
                    val remaining = (Instant.fromEpochMilliseconds(request.nextPollAtEpochMilliseconds) -
                        Instant.fromEpochMilliseconds(current)).inWholeMilliseconds
                    val seconds = remaining / 1000 + if (remaining % 1000 == 0L) 0 else 1
                    return WalletIssuanceOutcome.Deferred(record.sessionId, emptyList(),
                        listOf(WalletDeferredCredential(record.public.copy(intervalSeconds = seconds))))
                }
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
                val response = httpClient.pollDeferredCredential(request, preparedRequest, onNonceChallenge = { nonce ->
                    // This dispatch was rejected. Publish its exact successor before another prompt.
                    progress?.answered()
                    record = record.copy(
                        content = DeferredContent.Remote(request.copy(dpopNonce = nonce)),
                        claimed = false,
                    )
                    releasePoll(IssuanceReceiptStatus.PENDING)
                }) {
                    // A dismissed DPoP prompt can still be retried. Once dispatch is possible,
                    // persist only the local claim so a crash cannot expose secrets or allow replay.
                    val claim = DeferredRecord(
                        requiresReceiptTrust = record.requiresReceiptTrust,
                        content = DeferredContent.Polling,
                        claimed = true,
                        persistedSnapshot = record.persistedSnapshot,
                        public = WalletIssuanceContinuation(id, record.public.credentialConfigurationId),
                        sessionId = record.sessionId,
                        persistable = record.persistable,
                    )
                    retainDeferred(claim, preserveOnFailure = false)
                    // A failed checkpoint before dispatch can restore only the claim we just acquired.
                    record = record.copy(persistedSnapshot = claim.persistedSnapshot, checkpointed = false)
                    collectionReceipt = progress?.beginCollection(claim.persistedSnapshot)
                    currentCoroutineContext().ensureActive()
                    record = record.copy(claimed = true)
                }
                ensureContinuationOwned(record.persistedSnapshot)
                val updatedRequest = request.copy(dpopNonce = response.dpopNonce)
                record = record.copy(content = DeferredContent.Remote(updatedRequest))
                stage = WalletIssuanceErrorCode.PROTOCOL
                val legacyPending = response.status == HttpStatusCode.BadRequest && response.oauthError == "issuance_pending"
                if (response.status == HttpStatusCode.Accepted || legacyPending) {
                    val pendingBody = response.readCredential(legacyPending)
                    val pending = if (legacyPending) pendingBody.validateLegacyDeferredPendingResponse(request.transactionId)
                        else pendingBody.validateCredentialResponse(response.status.value, request.transactionId)
                    record = record.copy(
                        public = record.public.copy(intervalSeconds = pending.interval),
                        content = DeferredContent.Remote(updatedRequest.copy(
                            nextPollAtEpochMilliseconds = nextDeferredPoll(requireNotNull(pending.interval), nowEpochMilliseconds()))),
                        claimed = false,
                    )
                    releasePoll(IssuanceReceiptStatus.PENDING)
                    return WalletIssuanceOutcome.Deferred(record.sessionId, emptyList(), listOf(WalletDeferredCredential(record.public)))
                }
                if (response.status != HttpStatusCode.OK) {
                    // A gateway error can follow successful collection. Keep the claim even if
                    // an intermediary included an OAuth-shaped body or a nonce challenge.
                    if (!isCredentialRejection(response.status.value, response.oauthError)) {
                        throw IssuanceStageException(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN)
                    }
                    terminalDenial = response.oauthError in setOf("invalid_transaction_id", "credential_request_denied", "invalid_token")
                    stage = WalletIssuanceErrorCode.STORAGE
                    if (terminalDenial) {
                        // Keep the claim through retirement. A later receipt failure cannot reopen the transaction.
                        removeDeferred(record)
                        progress?.reconcilePending(emptyList())
                        progress?.finish(IssuanceReceiptStatus.FAILED)
                    } else {
                        record = record.copy(claimed = false)
                        releasePoll(IssuanceReceiptStatus.FAILED)
                    }
                    return failed(record.sessionId, WalletIssuanceErrorCode.ISSUER_RESPONSE,
                        deferredCredentials = if (terminalDenial) emptyList() else listOf(record.public))
                }
                val issued = response.readCredential()
                    .validateCredentialResponse(response.status.value, request.transactionId)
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
                        expectedConfiguration = configured?.configuration, typeMetadataHttpClient = httpClient,
                        credentialIssuer = request.credentialIssuer, issuanceSessionId = record.sessionId)
                } catch (error: IssuerNotTrustedException) {
                    return rejectIssuer(error, record.copy(notificationId = issued.notificationId).notificationTarget())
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
            copies?.addAll(received.credentials)
            val delivery = wallet.issuanceDelivery(record.sessionId)
            val committed = delivery?.committedIds(id).orEmpty()
            val pendingWrites = mutableListOf<StoredCredential>()
            for (credential in received.credentials) {
                if (!alreadyStored(credential, committed)) pendingWrites += credential
                else storedIds += credential.id
            }
            if (grant == null && remote == null) record.persistedSnapshot?.let { finishLocalWrite(id, it) }
            progress?.saving(id, storedIds)
            try {
                if (policy != null) received.credentials.forEach { policy.verify(it.receiptOrigin(), it.credential) }
                if (pendingWrites.isNotEmpty()) delivery?.validate(received.credentials)
            } catch (error: IssuerNotTrustedException) {
                return rejectIssuer(error)
            }
            suspend fun notifyIssuer(event: NotificationEvent) {
                val status = deliverCredentialNotification(httpClient, record.notificationTarget(), event) ?: return
                onNotification(status)
                history?.advanceIssuance(record.sessionId) { facts, links ->
                    // A later success cannot confirm an earlier delivery in the same offer.
                    facts.copy(notification = when {
                        facts.notification == null || facts.notification == status -> status
                        else -> HistoryNotification.Unconfirmed
                    }) to links
                }
            }
            var runningStorageObserver = false
            try {
                if (pendingWrites.isNotEmpty()) {
                    ensureContinuationOwned(record.persistedSnapshot)
                    beforeCredentialsStored(pendingWrites.size)
                }
                for (credential in pendingWrites) {
                    currentCoroutineContext().ensureActive()
                    ensureContinuationOwned(record.persistedSnapshot)
                    if (delivery == null) wallet.addCredential(credential)
                    else {
                        val completes = if (credential === pendingWrites.last()) CredentialIssuanceTarget(
                            requireNotNull(record.public.credentialConfigurationId), record.public.credentialIdentifier
                        ) else null
                        delivery.store(id, credential, completes)
                        wallet.notifyCredentialStatusInventoryChanged()
                    }
                    storedIds += credential.id
                    progress?.stored(credential.id)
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
                    !runningStorageObserver -> {
                        // A custom store can commit and then lose its acknowledgement. Leave notification
                        // to local-save recovery if all cards are present or readback is unavailable.
                        val missing = try {
                            received.credentials.any { !alreadyStored(it, committed) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                        if (missing) NotificationEvent.CREDENTIAL_FAILURE else null
                    }
                    storedIds.size == received.credentials.size -> NotificationEvent.CREDENTIAL_ACCEPTED
                    // A partially stored batch interrupted by a callback can still finish on resume.
                    else -> null
                }
                if (event != null) notifyIssuer(event)
                throw error
            }
            notifyIssuer(NotificationEvent.CREDENTIAL_ACCEPTED)
            progress?.savedDelivery(id)
            removeDeferred(record)
            WalletIssuanceOutcome.Stored(record.sessionId, storedIds, targets(storedIds))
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
                storedIds, if (terminalDenial || code == WalletIssuanceErrorCode.INVALID_SESSION) emptyList() else listOf(record.public),
                storedTargets = targets(storedIds))
        }
    }

    private suspend fun retainInterruptedDeferred(record: DeferredRecord) {
        // A returned/throwing local write is finished. Keep the prepared response for replay with the
        // same IDs. A lost remote response remains claimed because its issuer side effect is unknown.
        if (record.claimed && record.content !is DeferredContent.Received) return
        // An interrupted prompt owns no dispatch. Do not rewrite an already pending version.
        if (!record.claimed && record.checkpointed && record.content is DeferredContent.Remote) return
        val retained = if (record.claimed) record.copy(claimed = false) else record
        withContext(NonCancellable) {
            try {
                retainDeferred(retained)
            } catch (_: Exception) {
                // retainDeferred preserves the response in the owning runtime if checkpointing fails.
            }
        }
    }

    private fun DeferredRecord.notificationTarget() = IssuerNotificationTarget(
        notificationEndpoint = (notificationEndpoint ?: (content as? DeferredContent.Remote)?.request?.notificationEndpoint)
            ?.takeUnless { endpoints?.allows(it) == false },
        notificationId = notificationId,
        accessToken = accessToken
            ?: (content as? DeferredContent.Remote)?.request?.accessToken
            ?: "",
        tokenType = tokenType
            ?: (content as? DeferredContent.Remote)?.request?.tokenType
            ?: "Bearer",
        canSign = {
            val sender = keyMaterial ?: (content as? DeferredContent.Remote)?.request?.keyMaterial
            sender != null && canSignNotification(sender.keyId)
        },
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
        acceptedProvider: KeyAttestationProvider? = null,
        retryTokenRejection: Boolean = false,
        obtainToken: (suspend (suspend () -> Unit) -> TokenRequestBuilder.TokenResponse)? = null,
    ): WalletIssuanceOutcome {
        val copies = mutableListOf<StoredCredential>()
        return completeIssuance(copies, active, acceptedProvider, retryTokenRejection, obtainToken)
            .also { history?.issuanceResult(it, copies = copies) }
    }

    private suspend fun completeIssuance(
        copies: MutableList<StoredCredential>,
        active: ActiveSession,
        acceptedProvider: KeyAttestationProvider? = null,
        retryTokenRejection: Boolean = false,
        obtainToken: (suspend (suspend () -> Unit) -> TokenRequestBuilder.TokenResponse)? = null,
        saved: WalletIssuanceOutcome.Stored? = null,
    ): WalletIssuanceOutcome {
        val pending = active.pendingProof
        val storedIds = pending?.storedIds.orEmpty().toMutableList()
        val storedTargets = pending?.storedTargets.orEmpty().toMutableMap()
        if (saved != null) {
            storedIds += saved.credentialIds.filterNot { it in storedIds }
            storedTargets += saved.storedTargets
        }
        val deferredResults = mutableListOf<WalletIssuanceContinuation>()
        val progress = resultStore?.let {
            IssuanceProgress(runtime, active.public.id, null, ::nowEpochMilliseconds, storedIds, pending?.deferredIds.orEmpty())
        }
        // A retained grant has already been redeemed. Never reopen it as an offer.
        var tokenSubmitted = pending != null
        // Earlier deliveries can settle while the holder is approving the next proof. Take one
        // snapshot for the returned outcome, the next signing continuation and the grant receipt.
        var previousDeliveries = pending?.deferredIds.orEmpty()
        suspend fun reconcileDeliveries() {
            if (previousDeliveries.isEmpty()) return
            deferredResults.addAll(0, remainingDeliveries(previousDeliveries))
            previousDeliveries = emptyList()
            progress?.reconcilePending(deferredResults)
        }
        suspend fun failure(code: WalletIssuanceErrorCode): WalletIssuanceErrorCode {
            reconcileDeliveries()
            return progress?.failure(code) ?: code
        }
        return try {
            // Browser callbacks and retained grants can run in a newly opened wallet.
            val provider = if (pending != null || active.authorization != null) {
                val selected = requireNotNull(active.selections)
                try {
                    verifyKeyPolicy(active, selected)
                    resolveProvider(active, selected)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    throw IssuanceStageException(WalletIssuanceErrorCode.CRYPTO, error)
                }
            } else acceptedProvider
            val advertisedDpop = active.dpopAlgorithms()
            val token = pending?.token ?: checkNotNull(obtainToken).invoke {
                currentCoroutineContext().ensureActive()
                if (!tokenSubmitted) {
                    progress?.begin(IssuanceReceiptStage.TOKEN)
                    tokenSubmitted = true
                }
            }
            progress?.preparingCredential()
            val dpop = dpopAlgorithmsForToken(token.token_type, advertisedDpop)
            val deadline = pending?.expiresAt ?: minOf(
                active.expiresAtEpochMilliseconds,
                (now() + minOf(sessionPolicy.reviewTtl, token.expires_in?.seconds ?: sessionPolicy.reviewTtl)).toEpochMilliseconds(),
            )
            if (pending == null) emitEvent(WalletSessionEvent.issuance_token_obtained)
            fun continuation(target: CredentialIssuanceTarget, afterDelivery: String? = null) =
                PendingIssuanceProof(token.copy(refresh_token = null), active.tokenRequestAnonymous, deadline,
                    target, storedIds.toList(), deferredResults.map { it.id }.filterNot { it == afterDelivery },
                    storedTargets, afterDelivery)
            try {
                issueCredentials(active, token, dpop, storedIds, storedTargets, deferredResults, progress, provider, copies)
            } catch (dismissed: SigningDismissed) {
                reconcileDeliveries()
                val proof = continuation(dismissed.failure.target)
                progress?.finish(IssuanceReceiptStatus.PENDING)
                val retained = retainGrant(active, proof)
                if (!retained) progress?.finish(IssuanceReceiptStatus.FAILED)
                return failed(active.public.id, WalletIssuanceErrorCode.CRYPTO, storedIds, deferredResults,
                    dismissed.failure, retry = IssuanceRetry.SIGNING.takeIf { retained }, storedTargets = storedTargets,
                    message = "Signing approval was not completed. Approve signing to continue this issuance.".takeIf { retained })
            } catch (error: IssuanceStageException) {
                // A failed local write has a durable response. Only the untouched tail can use the grant again.
                val storage = (error.cause as? CredentialIssuanceException)?.storageOutcome
                val delivery = storage?.deferredCredentials?.singleOrNull()?.id
                val next = error.failure?.notAttempted?.firstOrNull()
                if (error.code != WalletIssuanceErrorCode.STORAGE || next == null || delivery == null ||
                    wallet.issuanceDelivery(active.public.id) == null
                ) throw error
                reconcileDeliveries()
                if (!retainGrant(active, continuation(next, delivery))) throw error
                return failed(active.public.id, failure(error.code), storedIds, deferredResults, error.failure,
                    storedTargets = storedTargets)
            }
            reconcileDeliveries()
            progress?.finish(if (deferredResults.isEmpty()) IssuanceReceiptStatus.STORED else IssuanceReceiptStatus.PENDING)
            removeSession(active.public.id)
            if (deferredResults.any { it.credentialConfigurationId == null }) {
                return failed(active.public.id, WalletIssuanceErrorCode.STORAGE, storedIds, deferredResults,
                    storedTargets = storedTargets, message = "Could not confirm an earlier delivery. Refresh pending credentials to check its status.")
            }
            if (deferredResults.isNotEmpty()) {
                WalletIssuanceOutcome.Deferred(active.public.id, storedIds, deferredResults.map(::WalletDeferredCredential), storedTargets)
            } else {
                emitEvent(WalletSessionEvent.issuance_completed)
                WalletIssuanceOutcome.Stored(active.public.id, storedIds, storedTargets)
            }
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                try {
                    if (tokenSubmitted) removeSession(active.public.id)
                    else restoreOffer(active, active.expiresAtEpochMilliseconds)
                } catch (cleanup: Exception) {
                    error.addSuppressed(cleanup)
                }
            }
            throw error
        } catch (error: KeyUseAuthorizationException) {
            if (!tokenSubmitted && error.failure == KeyUseAuthorizationFailure.AuthorizationNotCompleted) {
                restoreOfferAfterFailure(active, WalletIssuanceErrorCode.CRYPTO, deadline = active.expiresAtEpochMilliseconds)
            } else {
                failAndRemove(active, failure(WalletIssuanceErrorCode.CRYPTO), storedIds, deferredResults, storedTargets = storedTargets)
            }
        } catch (error: TokenRequestException) {
            log.warn { "Issuance token request failed with status ${error.statusCode} for ${active.public.offer.grant}" }
            // RFC 6749 §5.2 allows 401 for client authentication. Only a 400 invalid_grant
            // can offer the holder another transaction-code attempt.
            if ((error.statusCode == 400 && !error.oauthError.isNullOrBlank()) ||
                (error.statusCode == 401 && error.oauthError in setOf("invalid_client", "use_dpop_nonce"))
            ) progress?.answered()
            val code = failure(if (error.statusCode == 0) WalletIssuanceErrorCode.NETWORK else WalletIssuanceErrorCode.ISSUER_RESPONSE)
            if (retryTokenRejection && storedIds.isEmpty() && error.statusCode == 400 && error.oauthError == "invalid_grant") {
                restoreOfferAfterFailure(active, code)
            } else {
                val providerRequired = error.oauthError == "invalid_client" && attestationAssembler == null &&
                    active.resolved.authorizationServerMetadata.tokenEndpointAuthMethodsSupported
                        ?.singleOrNull() == ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH &&
                    parseManualClientAttestationHeaders(active.request.tokenRequestHeaders) == null
                failAndRemove(active, code, storedIds, storedTargets = storedTargets,
                    message = WALLET_PROVIDER_REQUIRED_RECOVERY.takeIf { providerRequired })
            }
        } catch (error: WalletProviderAuthenticationException) {
            failAndRemove(active, failure(WalletIssuanceErrorCode.AUTHORIZATION_FAILED), storedIds, deferredResults,
                storedTargets = storedTargets, message = error.message)
        } catch (error: IssuanceStageException) {
            val cause = (error.cause as? CredentialIssuanceException)?.cause ?: error.cause
            val recovery = when (cause) {
                is WalletProviderRequiredException -> WALLET_PROVIDER_REQUIRED_RECOVERY
                is WalletProviderAuthenticationException -> cause.message
                else -> null
            }
            failAndRemove(active, failure(error.code), storedIds, deferredResults, error.failure,
                storedTargets, message = error.publicMessage ?: recovery)
        } catch (_: IllegalArgumentException) {
            failAndRemove(active, failure(WalletIssuanceErrorCode.PROTOCOL), storedIds, deferredResults, storedTargets = storedTargets)
        } catch (error: Exception) {
            failAndRemove(active, failure(error.walletProviderFailureCode() ?: WalletIssuanceErrorCode.ISSUER_RESPONSE), storedIds, deferredResults, storedTargets = storedTargets)
        }
    }

    private suspend fun remainingDeliveries(ids: List<String>): List<WalletIssuanceContinuation> =
        ids.mapNotNull { id ->
            try {
                val cached = mutex.withLock { deferred[id] }
                val persisted = sessionStore?.get(deferredRecordId(id))
                when {
                    cached != null && (!cached.persistable || sessionStore == null || cached.persistedSnapshot == persisted) -> cached.public
                    persisted != null -> json.decodePersistedDeferred(persisted).public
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
        selections: List<T>, resolved: ResolvedSessionOffer, selection: (T) -> WalletCredentialSelection,
    ): List<T> {
        val first = selections.indexOfFirst { selection(it).includes(target) }
        require(first >= 0) { "Issuance target is outside the accepted selection" }
        val remaining = selections.drop(first)
        // A pre-upgrade checkpoint can predate grant validation. Both retained flows use
        // details when supported, otherwise scopes when all accepted configurations have one.
        val metadata = resolved.issuerMetadata.metadata
        val ids = selections.map { selection(it).credentialConfigurationId }.distinct()
        val selector = CredentialRequestBuilder.preAuthorizedTokenParameters(metadata, ids, resolved.authorizationServerMetadata)
        val checked = token.checkedGrant(metadata, ids, selector)
        val granted = CredentialRequestBuilder.resolveTargets(metadata, ids, checked.authorization_details, checked.scope)
        require(target in granted) { "Issuance target is outside the grant" }
        return remaining.filter { granted.any(selection(it)::includes) }
    }

    private suspend fun retainGrant(active: ActiveSession, proof: PendingIssuanceProof): Boolean {
        if (proof.expiresAt <= nowEpochMilliseconds()) {
            invalidateActiveSessionBestEffort(active.public.id, active)
            return false
        }
        return try {
            mutex.withLock {
                if (sessions[active.public.id] !== active || active.state != SessionState.PROCESSING) return@withLock false
                val state = if (proof.afterDelivery == null) SessionState.AWAITING_SIGNATURE else SessionState.AWAITING_DELIVERY
                val awaiting = active.copy(state = state, pendingProof = proof,
                    selections = proof.remainingSelections(requireNotNull(active.selections), active.resolved) { it.selection },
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

    private fun ActiveSession.remainingTargets(token: TokenRequestBuilder.TokenResponse): List<ResolvedCredentialIssuanceTarget> {
        val metadata = resolved.issuerMetadata.metadata
        val granted = grantedCredentialSelections(metadata, requireNotNull(selections), token.authorization_details, token.scope)
        val delivery = wallet.issuanceDelivery(public.id)
        val targets = if (delivery == null) granted else {
            val offered = granted.mapTo(mutableSetOf()) { it.target }
            val outstanding = try {
                delivery.outstandingTargets(offered)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw IssuanceStageException(WalletIssuanceErrorCode.STORAGE, error)
            }
            // Never infer dataset identity from grant order, counts or a replacement identifier.
            if (pendingProof == null && !offered.containsAll(outstanding)) {
                throw IssuanceStageException(WalletIssuanceErrorCode.INVALID_INPUT,
                    publicMessage = "The issuer did not grant the remaining datasets. Request a matching offer.")
            }
            granted.filter { it.target in outstanding }
        }
        val startIndex = pendingProof?.target?.let { target -> targets.indexOfFirst { it.target == target } } ?: 0
        require(startIndex in targets.indices)
        return targets.drop(startIndex)
    }

    private suspend fun issueCredentials(
        active: ActiveSession,
        token: TokenRequestBuilder.TokenResponse,
        dpopAlgorithms: Set<String>?,
        storedIds: MutableList<String>,
        storedTargets: MutableMap<String, CredentialIssuanceTarget>,
        deferredResults: MutableList<WalletIssuanceContinuation>,
        progress: IssuanceProgress?,
        provider: KeyAttestationProvider?,
        copies: MutableList<StoredCredential>,
    ) {
        val metadata = active.resolved.issuerMetadata.metadata
        val targets = active.remainingTargets(token)
        try {
            executeCredentialTargets(
                wallet, httpClient, metadata,
                targets,
                CredentialIssuanceAccess(token.access_token, active.keyMaterial, dpopAlgorithms,
                    active.clientId.takeUnless { active.tokenRequestAnonymous },
                    walletClientId = active.clientId, keyAttestationProvider = provider),
                sessions = this, sessionId = active.public.id, progress = progress,
                labelFor = { active.public.offer.credentialName(it) },
                ensureOwned = { ensureContinuationOwned(active.persistedSnapshot) },
                beforeProof = { checkPolicy(active.keyMaterial.keyId, active.request.requiredKeyPolicy) },
                onEvent = ::emitEvent,
                onCredentialStored = { entry, target ->
                    copies += entry
                    storedIds += entry.id
                    storedTargets[entry.id] = target
                },
                onDeferredCredential = { deferredResults += WalletIssuanceContinuation(
                    requireNotNull(it.deferredCredentialId), it.credentialConfigurationId, it.intervalSeconds, it.credentialIdentifier) },
            )
        } catch (error: CredentialIssuanceException) {
            error.storageOutcome?.let { outcome ->
                // The card store may have acknowledged a write before the result or observer failed.
                for (id in outcome.storedCredentialIds) if (id !in storedIds) storedIds += id
                storedTargets.putAll(outcome.storedTargets)
                deferredResults += outcome.deferredCredentials
            }
            val cause = error.cause
            if (cause is CredentialEndpointException && isCredentialRejection(cause.statusCode, cause.credentialError?.error)) {
                progress?.answered()
            }
            if (error.failure.stage == CredentialIssuanceStage.PROOF &&
                cause is KeyUseAuthorizationException && cause.failure == KeyUseAuthorizationFailure.AuthorizationNotCompleted) {
                throw SigningDismissed(error.failure)
            }
            val code = error.storageOutcome?.error?.code ?: (cause as? IssuanceStageException)?.code ?: cause.walletProviderFailureCode() ?: when {
                cause is NonceRequestException -> when (cause.error) {
                    NonceRequestError.INVALID_ENDPOINT -> WalletIssuanceErrorCode.ISSUER_METADATA
                    NonceRequestError.NETWORK -> WalletIssuanceErrorCode.NETWORK
                    NonceRequestError.ISSUER_RESPONSE -> WalletIssuanceErrorCode.ISSUER_RESPONSE
                    NonceRequestError.INVALID_RESPONSE -> WalletIssuanceErrorCode.PROTOCOL
                }
                cause is IssuerNotTrustedException -> cause.errorCode()
                error.failure.stage == CredentialIssuanceStage.PROOF -> WalletIssuanceErrorCode.CRYPTO
                cause is CredentialEndpointException -> WalletIssuanceErrorCode.ISSUER_RESPONSE
                cause is IllegalArgumentException || error.failure.stage == CredentialIssuanceStage.RESPONSE -> WalletIssuanceErrorCode.PROTOCOL
                error.failure.stage == CredentialIssuanceStage.STORAGE -> WalletIssuanceErrorCode.STORAGE
                else -> WalletIssuanceErrorCode.NETWORK
            }
            // Credential storage failures are already logged when converted to an outcome.
            if (code == WalletIssuanceErrorCode.STORAGE && error.storageOutcome == null) {
                log.error { "Could not store issuance progress for session (${error::class.simpleName})" }
            }
            throw IssuanceStageException(code, error, error.failure)
        }
    }

    // OpenID4VCI §§8.3.1 and 9.3 use a request error or an RFC 6750 authorization error.
    private fun isCredentialRejection(status: Int, error: String?): Boolean = when (status) {
        400 -> !error.isNullOrBlank()
        401 -> error in setOf("invalid_token", "invalid_dpop_proof", "use_dpop_nonce", "invalid_client")
        403 -> error == "insufficient_scope"
        else -> false
    }

    private suspend fun tokenForPreAuthorized(
        active: ActiveSession,
        preAuthorizedCode: String,
        transactionCode: String?,
        beforeSubmission: suspend () -> Unit,
    ): TokenRequestBuilder.TokenResponse {
        val metadata = active.resolved.authorizationServerMetadata
        val tokenEndpoint = requireNotNull(metadata.tokenEndpoint) { "Authorization server has no token endpoint" }
        val attestationJwt = if (parseManualClientAttestationHeaders(active.request.tokenRequestHeaders) == null) {
            obtainAttestationJwt(active)
        } else null
        val anonymous = metadata.preAuthorizedGrantAnonymousAccessSupported == true &&
            active.request.tokenRequestHeaders.isEmpty() && attestationJwt == null
        active.tokenRequestAnonymous = anonymous
        val issuer = active.resolved.issuerMetadata.metadata
        val configurations = requireNotNull(active.selections).map { it.selection.credentialConfigurationId }
        val parameters = CredentialRequestBuilder.preAuthorizedTokenParameters(issuer, configurations, metadata)
        val token = TokenRequestBuilder.forPreAuthorizedGrant(active.clientId, httpClient).beforeSubmission(beforeSubmission).exchangePreAuthorizedCode(
            tokenEndpoint = tokenEndpoint,
            preAuthorizedCode = preAuthorizedCode,
            txCode = transactionCode,
            additionalParameters = parameters,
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
        return token.checkedGrant(issuer, configurations, parameters)
    }

    private suspend fun tokenForAuthorizationCode(
        active: ActiveSession,
        code: String,
        codeVerifier: String,
        beforeSubmission: suspend () -> Unit,
    ): TokenRequestBuilder.TokenResponse {
        val metadata = active.resolved.authorizationServerMetadata
        val tokenEndpoint = requireNotNull(metadata.tokenEndpoint) { "Authorization server has no token endpoint" }
        val attestationJwt = if (parseManualClientAttestationHeaders(active.request.tokenRequestHeaders) == null) {
            obtainAttestationJwt(active)
        } else null
        active.tokenRequestAnonymous = false
        val token = TokenRequestBuilder(active.clientConfiguration(), httpClient).beforeSubmission(beforeSubmission).exchangeAuthorizationCode(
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
        val issuer = active.resolved.issuerMetadata.metadata
        val configurations = requireNotNull(active.selections).map { it.selection.credentialConfigurationId }.distinct()
        val scope = CredentialRequestBuilder.authorizationScope(issuer, configurations, metadata)
        return token.checkedGrant(issuer, if (scope == null) configurations else emptyList(), scope)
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
                } catch (error: KeyUseAuthorizationException) {
                    throw error
                } catch (error: Exception) {
                    throw IssuanceStageException(WalletIssuanceErrorCode.CRYPTO, error)
                }
            }
        }

    private fun adaptPreparation(
        prepare: (suspend (WalletIssuanceBatchSession, List<WalletCredentialSelection>?) -> List<WalletCredentialSelection>?)?,
    ): (suspend (WalletIssuanceOfferReview) -> List<PreparedCredential>?)? {
        if (prepare == null) return null
        return { review ->
            prepare(review.session, review.acceptedCredentials?.map { it.selection })?.map { PreparedCredential(it) }
        }
    }

    private val ActiveSession.hasFixedHolders: Boolean
        get() = optInHolderDids && selections != null

    private val ReviewedCredentialSelection.configurationId: String
        get() = when (this) {
            is ReviewedCredentialSelection.Existing -> selection.credentialConfigurationId
            is ReviewedCredentialSelection.NewKeys -> credentialConfigurationId
        }

    private fun ActiveSession.requireBrowserSelection(ids: List<String>) {
        val offered = resolved.offeredCredentials.map { it.credentialConfigurationId }
        require(ids.all { it in offered }) { "Credential configuration was not offered" }
        resolved.authorizationServerMetadata.requireBrowserSelection(resolved.issuerMetadata.metadata, ids)
    }

    private fun recordReview(
        active: ActiveSession,
        reviewed: List<ReviewedCredentialSelection>?,
        hasPreparation: Boolean,
    ) {
        if (!optInHolderDids) return
        if (active.hasFixedHolders) {
            // A reopened offer exposes the resolved default key, even if the caller originally omitted it.
            // Compare against the retained binding without preparing keys or consulting today's defaults.
            val matches = when {
                active.reviewedSelections != null -> reviewed == active.reviewedSelections
                reviewed == null -> !hasPreparation
                else -> reviewed == active.acceptedCredentials()?.map { ReviewedCredentialSelection.Existing(it.selection) }
            }
            if (!matches) {
                throw InvalidIssuanceHolder("Retry with the accepted credentials or start a new offer to change them.")
            }
            return
        }
        if (!hasPreparation && (active.reviewedSelections != null || active.public.offer.credentials.size != 1)) {
            throw InvalidIssuanceHolder("Specify which credentials to accept from this offer.")
        }
        active.reviewedSelections = reviewed
    }

    private suspend fun ActiveSession.prepareSelections(
        prepare: (suspend (WalletIssuanceOfferReview) -> List<PreparedCredential>?)?,
    ): List<PreparedCredential>? {
        if (hasFixedHolders || prepare == null) return null
        val review = review()
        // Check the whole request before the mobile adapter allocates any keys.
        val choices = reviewedSelections
        if (choices != null && choices.any { it is ReviewedCredentialSelection.NewKeys }) {
            choices.forEachIndexed { index, choice ->
                val id = choice.configurationId
                when (requireNotNull(review.holderBindingRequirements[id]) { "Credential configuration was not offered" }) {
                    IssuanceBindingRequirement.Unsupported -> unsupportedBinding(index)
                    is IssuanceBindingRequirement.Did -> if (choice is ReviewedCredentialSelection.NewKeys) {
                        throw IssuanceBindingException(
                            IssuanceBindingFailure(IssuanceBindingFailureReason.MISSING_DID, index),
                            "Select existing keys with matching holder DIDs. New keys are created without DIDs.",
                        )
                    }
                    IssuanceBindingRequirement.NoProof, IssuanceBindingRequirement.DirectKey -> Unit
                }
            }
        }
        return prepare(review)
    }

    private suspend fun acceptSelections(
        active: ActiveSession,
        credentials: List<PreparedCredential>?,
    ): KeyAttestationProvider? {
        val previous = active.selections
        val selected = if (previous != null) {
            require(credentials == null || credentials == previous.map { PreparedCredential(it.selection, it.generatedForOffer) }
                || credentials == active.acceptedCredentials()) {
                "Cannot change accepted holders. Start a new issuance session."
            }
            previous
        } else wallet.resolveCredentialSelections(
            credentials?.map { it.selection.copy(holderBindings = it.selection.holderBindings.toList()) },
            active.resolved.offeredCredentials.map { it.credentialConfigurationId },
            active.resolved.issuerMetadata.metadata, active.keyMaterial,
            active.request.did ?: if (optInHolderDids) wallet.defaultDid() else null,
        ).mapIndexed { index, selection -> selection.copy(generatedForOffer = credentials?.get(index)?.generatedForOffer == true) }
        verifyKeyPolicy(active, selected)
        val provider = resolveProvider(active, selected)
        active.selections = selected
        history?.advanceIssuance(active.public.id) { facts, links ->
            facts.copy(issuance = (facts.issuance ?: HistoryIssuance()).withSelections(selected)) to links
        }
        return provider
    }

    private suspend fun checkPolicy(keyId: String, policy: String?) {
        if (policy != null) {
            val check = requireNotNull(checkKeyPolicy) { "The selected key needs a host policy check" }
            check(keyId, policy)
        }
    }

    private suspend fun verifyKeyPolicy(active: ActiveSession, selected: List<ResolvedWalletCredentialSelection>) {
        val policy = active.request.requiredKeyPolicy ?: return
        checkPolicy(active.keyMaterial.keyId, policy)
        val expected = active.keyMaterial.exportPublicJwkObject()
        require(selected.all { target -> target.bindings.all { binding ->
            binding.material.keyId == active.keyMaterial.keyId &&
                publicJwkMatches(binding.material.exportPublicJwkObject(), expected)
        } }) { "The required key policy limits issuance to the selected identity" }
    }

    private suspend fun resolveProvider(
        active: ActiveSession,
        selected: List<ResolvedWalletCredentialSelection>,
    ): KeyAttestationProvider? {
        if (selected.none { active.requiresKeyAttestation(it.selection.credentialConfigurationId) }) return null
        require(!active.requiresKeyAttestationResolver || wallet.hasKeyAttestationResolver()) {
            "Reopen the wallet with its issuer-specific key attestation resolver"
        }
        val provider = wallet.keyAttestationProviderFor(active.resolved.issuerMetadata.metadata.credentialIssuer)
            ?: throw WalletProviderRequiredException(WALLET_PROVIDER_REQUIRED_RECOVERY)
        require(provider !is WalletProviderHttpClient || !active.clientId.isNullOrBlank()) {
            "The Wallet Provider needs the wallet OAuth client ID"
        }
        return provider
    }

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
                credentialIssuerLocations = resolved.issuerMetadata.metadata.authorizationDetailLocations(),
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
            credentialIssuerLocations = resolved.issuerMetadata.metadata.authorizationDetailLocations(),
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
    ): ActiveSession? = claim(sessionId, expected, grant) { Unit }?.first

    // Validate against the very record being claimed. A mismatched callback must not change state,
    // refresh keys or write a processing marker that blocks the rightful return after restart.
    private suspend fun <T : Any> claim(
        sessionId: String, expected: SessionState, grant: WalletIssuanceGrant? = null, validate: (ActiveSession) -> T?,
    ): Pair<ActiveSession, T>? {
        val active = loadActive(sessionId) ?: return null
        val checked = mutex.withLock {
            if (sessions[sessionId] !== active || active.state != expected ||
                active.expiresAtEpochMilliseconds <= nowEpochMilliseconds() ||
                (grant != null && active.resolved.grant != grant)
            ) return null
            val result = validate(active) ?: return null
            // Policy keys can rotate between opens. Remember the requirement, never the old keys.
            if (active.requiresReceiptTrust && wallet.receiptTrust == null) {
                throw IssuanceStageException(WalletIssuanceErrorCode.INVALID_INPUT, publicMessage = MISSING_RECEIPT_TRUST)
            }
            active.requiresReceiptTrust = wallet.receiptTrust != null
            active.requiresKeyAttestationResolver = active.requiresKeyAttestationResolver || wallet.hasKeyAttestationResolver()
            active.state = SessionState.PROCESSING
            result
        }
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
        return active to checked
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

    private suspend fun loadActive(sessionId: String): ActiveSession? {
        if (mutex.withLock { runtime.closed }) return null
        val cached = mutex.withLock { sessions[sessionId] }
        val store = sessionStore
        suspend fun readRecord() = try {
            store?.get(activeRecordId(sessionId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw IssuanceSessionStorageException(error)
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
        val persisted = record.pendingActive()
            ?: throw IssuanceStageException(WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN)
        require(persisted.public.id == sessionId) { "Stored issuance session identifier is invalid" }
        if (persisted.expiresAtEpochMilliseconds <= nowEpochMilliseconds()) {
            mutex.withLock { removeUnchangedRecord(record) }
            return null
        }

        val resolved = persisted.restoreOffer(json)
        persisted.request.dedicatedAuthorizationServer?.let {
            require(it == resolved.authorizationServerMetadata.issuer && persisted.request.redirectUri != null) {
                "Stored dedicated registration does not match the authorization server"
            }
        }
        try {
            endpoints?.check(resolved.issuerMetadata.metadata)
            endpoints?.check(resolved.authorizationServerMetadata)
        } catch (error: IllegalArgumentException) {
            throw IssuanceStageException(WalletIssuanceErrorCode.INVALID_INPUT, error)
        }
        val request = WalletIssuanceOfferRequest(
            offerJson = persisted.offer?.let { Json.parseToJsonElement(it).jsonObject },
            credentialIssuer = resolved.issuerMetadata.metadata.credentialIssuer.takeIf { resolved.offer == null },
            credentialConfigurationIds = resolved.offeredCredentials.map { it.credentialConfigurationId }.takeIf { resolved.offer == null },
            keyId = persisted.request.keyId,
            did = persisted.request.did,
            tokenRequestHeaders = persisted.request.tokenRequestHeaders,
            requiredKeyPolicy = persisted.request.requiredKeyPolicy,
        )
        val keyMaterial = resolvePersistedKeyMaterial(persisted.request.keyId, persisted.selectedPublicJwk)
        require((persisted.authorization != null) == (persisted.codeVerifier != null)) {
            "Stored issuance session PKCE binding is invalid"
        }
        when (persisted.state) {
            SessionState.AWAITING_ACCEPTANCE -> require(persisted.pendingProof == null && persisted.authorization == null) {
                "Stored review session already contains authorization state"
            }

            SessionState.AWAITING_SIGNATURE, SessionState.AWAITING_DELIVERY -> require(
                persisted.pendingProof != null && persisted.selections != null &&
                (persisted.pendingProof.afterDelivery != null) == (persisted.state == SessionState.AWAITING_DELIVERY) &&
                persisted.authorization == null && persisted.pendingProof.expiresAt == persisted.expiresAtEpochMilliseconds) {
                "Stored issuance continuation is incomplete"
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
            requiresReceiptTrust = persisted.requiresReceiptTrust,
            requiresKeyAttestationResolver = persisted.request.requiresKeyAttestationResolver,
            dedicatedAuthorizationServer = persisted.request.dedicatedAuthorizationServer,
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
                val remaining = persisted.pendingProof?.remainingSelections(accepted, resolved) { it.selection } ?: accepted
                remaining.map { ResolvedWalletCredentialSelection(it.selection, restoreBindings(it.bindings), it.generatedForOffer) }
            },
        )
        return mutex.withLock {
            if (runtime.closed) return@withLock null
            sessions[sessionId] ?: if (readRecord() == record) {
                active.also { sessions[sessionId] = it }
            } else null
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

    // Only the caller that owns the claim can finish it. Other runtimes need no grant or PKCE secret.
    // Released shared stores can also contain a full session in PROCESSING.
    private fun WalletIssuanceSessionRecord.pendingActive(): PersistedActiveSession? =
        if (payload == PROCESSING_MARKER) null
        else json.decodeFromString<PersistedActiveSession>(payload).takeUnless { it.state == SessionState.PROCESSING }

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
        val payload = if (active.state == SessionState.PROCESSING) PROCESSING_MARKER
            else json.encodeToString(active.snapshot())
        val expected = active.persistedSnapshot
        val replacement = WalletIssuanceSessionRecord(
            id = activeRecordId(active.public.id),
            sessionId = active.public.id,
            kind = WalletIssuanceSessionRecordKind.ACTIVE_SESSION,
            payload = payload,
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

    private suspend fun ActiveSession.snapshot() = PersistedActiveSession(
        requiresReceiptTrust = requiresReceiptTrust,
        reviewedSelections = reviewedSelections,
        selections = selections?.map { PersistedCredentialSelection(it.selection, persistBindings(it.bindings), it.generatedForOffer) },
        public = public,
        request = PersistedRequest(
            keyId = keyId,
            did = request.did,
            clientId = clientId,
            redirectUri = redirectUri,
            tokenRequestHeaders = request.tokenRequestHeaders,
            requiredKeyPolicy = request.requiredKeyPolicy,
            requiresKeyAttestationResolver = requiresKeyAttestationResolver,
            dedicatedAuthorizationServer = dedicatedAuthorizationServer,
        ),
        offer = resolved.offer?.let { json.encodeToString(it) },
        issuerMetadata = json.encodeToString(resolved.issuerMetadata),
        authorizationServerMetadata = json.encodeToString(resolved.authorizationServerMetadata),
        selectedPublicJwk = keyMaterial.exportPublicJwkObject().toString(),
        authorization = authorization?.public,
        codeVerifier = authorization?.pkce?.codeVerifier,
        state = state,
        pendingProof = pendingProof.takeIf { state == SessionState.AWAITING_SIGNATURE || state == SessionState.AWAITING_DELIVERY },
        expiresAtEpochMilliseconds = expiresAtEpochMilliseconds,
        attestationChallenge = attestationChallenge,
        authorizationServerDpopNonce = authorizationServerDpopNonce,
    )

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
            if (it.kind == WalletIssuanceSessionRecordKind.RESULT) {
                return@filter it.updatedAtEpochMilliseconds <= now - receiptLifetime.inWholeMilliseconds
            }
            it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION &&
                it.pendingActive()?.let { active -> active.expiresAtEpochMilliseconds <= now } == true
        }
        expired.forEach { record ->
            mutex.withLock { removeUnchangedRecord(record) }
        }
        val stale = records
            .filterNot { expired.any { removed -> removed.id == it.id } }
            .filter { it.kind == WalletIssuanceSessionRecordKind.ACTIVE_SESSION &&
                it.pendingActive() != null }
            .sortedByDescending { it.updatedAtEpochMilliseconds }
            .drop(MAX_ACTIVE_SESSIONS)
        stale.forEach { record ->
            mutex.withLock { removeUnchangedRecord(record) }
        }
    }

    private suspend fun retainDeferred(record: DeferredRecord, preserveOnFailure: Boolean = true): Unit = mutex.withLock {
        check(!runtime.closed) { "Wallet issuance is closed" }
        record.checkpointed = false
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
                requiresReceiptTrust = record.requiresReceiptTrust,
                content = when (val content = record.content) {
                    DeferredContent.Polling -> PersistedDeferredContent.Polling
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
                // Two polls can otherwise produce the same marker within one clock tick.
                updatedAtEpochMilliseconds = maxOf(nowEpochMilliseconds(),
                    record.persistedSnapshot?.updatedAtEpochMilliseconds?.plus(1) ?: Long.MIN_VALUE),
            )
            val expected = record.persistedSnapshot
            if (expected == null) store.put(replacement)
            else check(runtime.compareAndSet(expected, replacement)) { "Issuance continuation changed during the operation" }
            record.persistedSnapshot = replacement
            record.checkpointed = true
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
        issuer: String? = null,
        notificationEndpoint: String? = null,
        notificationId: String? = null,
        accessToken: String? = null,
        tokenType: String? = null,
        dpop: Set<String>? = null,
        keyMaterial: WalletKeyStoreEntry? = null,
        progress: IssuanceProgress? = null,
    ): WalletIssuanceOutcome {
        require(credentials.isNotEmpty())
        val public = WalletIssuanceContinuation(Uuid.random().toString(), configurationId, credentialIdentifier = credentialIdentifier)
        val record = DeferredRecord(
            requiresReceiptTrust = wallet.receiptTrust != null,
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
            // Isolated fetches and polls have no surrounding offer to record the save.
            val standalone = history?.takeIf { sessionId == null }
            standalone?.beginIssuance(record.sessionId, issuer)
            try {
                withContext(NonCancellable) {
                    retainDeferred(record)
                    progress?.deferred(public.id)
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
                    .also { standalone?.issuanceResult(it) }
            }
            currentCoroutineContext().ensureActive()
            return resumeDeferredClaimed(public.id, beforeCredentialsStored, onCredentialStored, progress)
                .also { standalone?.issuanceResult(it, copies = credentials) }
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
            requiresReceiptTrust = wallet.receiptTrust != null,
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
                nextPollAtEpochMilliseconds = nextDeferredPoll(requireNotNull(public.intervalSeconds), nowEpochMilliseconds()),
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
                DeferredContent.Polling -> content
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
        val persisted = json.decodePersistedDeferred(record)
        require(persisted.public.id == id && persisted.sessionId == record.sessionId) {
            "Stored deferred credential binding is invalid"
        }
        val content = when (val content = persisted.content) {
            PersistedDeferredContent.Polling -> DeferredContent.Polling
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
            requiresReceiptTrust = persisted.requiresReceiptTrust,
            content = content,
            claimed = persisted.claimed,
            persistedSnapshot = record,
            checkpointed = true,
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
                if (!removeUnchangedRecord(it)) throw IssuanceStageException(WalletIssuanceErrorCode.INVALID_SESSION)
            }
            deferred.remove(record.public.id)
        }
    }

    /** Called under the runtime mutex; atomic stores also exclude other service processes. */
    private suspend fun removeUnchangedRecord(record: WalletIssuanceSessionRecord): Boolean {
        if (!runtime.compareAndSet(record, null)) return false
        when (record.kind) {
            WalletIssuanceSessionRecordKind.AUTHORIZATION_BINDING,
            WalletIssuanceSessionRecordKind.CLIENT_ATTESTATION_FRESHNESS, WalletIssuanceSessionRecordKind.RESULT -> Unit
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
        deadline: Long = Long.MAX_VALUE,
        from: Set<SessionState> = setOf(SessionState.PROCESSING),
    ): Boolean = mutex.withLock {
        if (sessions[active.public.id] !== active || active.state !in from) return@withLock false
        val current = nowEpochMilliseconds()
        if (deadline <= current) {
            sessions.remove(active.public.id)
            removePersistedActive(active)
            return@withLock false
        }
        val restored = active.copy(
            state = SessionState.AWAITING_ACCEPTANCE,
            authorization = null,
            expiresAtEpochMilliseconds = minOf(deadline, current + sessionPolicy.reviewTtl.inWholeMilliseconds),
        )
        persistActive(restored)
        sessions[active.public.id] = restored
        true
    }

    private suspend fun restoreOfferAfterFailure(
        active: ActiveSession,
        code: WalletIssuanceErrorCode,
        message: String? = null,
        deadline: Long = Long.MAX_VALUE,
        bindingFailure: IssuanceBindingFailure? = null,
    ): WalletIssuanceOutcome.Failed {
        val canRetry = try {
            restoreOffer(active, deadline)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return failAndRemove(active, (error as? IssuanceStageException)?.code ?: WalletIssuanceErrorCode.STORAGE)
        }
        return failed(active.public.id, code, retry = IssuanceRetry.OFFER.takeIf { canRetry }, message = message,
            bindingFailure = bindingFailure)
    }

    private suspend fun rollbackAuthorizationStart(active: ActiveSession) = withContext<Unit>(NonCancellable) {
        try {
            restoreOffer(active, from = setOf(SessionState.PROCESSING, SessionState.AWAITING_CALLBACK))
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
        storedTargets: Map<String, CredentialIssuanceTarget> = emptyMap(),
        message: String? = null,
    ): WalletIssuanceOutcome.Failed {
        invalidateActiveSessionBestEffort(active.public.id, expected = active)
        return failed(active.public.id, code, storedIds, deferredCredentials, failure,
            storedTargets = storedTargets, message = message)
    }

    private suspend fun failed(
        sessionId: String,
        code: WalletIssuanceErrorCode,
        storedIds: List<String> = emptyList(),
        deferredCredentials: List<WalletIssuanceContinuation> = emptyList(),
        failure: CredentialIssuanceFailure? = null,
        retry: IssuanceRetry? = null,
        message: String? = null,
        storedTargets: Map<String, CredentialIssuanceTarget> = emptyMap(),
        bindingFailure: IssuanceBindingFailure? = null,
    ): WalletIssuanceOutcome.Failed {
        emitEvent(WalletSessionEvent.issuance_failed)
        return WalletIssuanceOutcome.Failed(
            sessionId = sessionId,
            error = WalletIssuanceError(
                code = code,
                message = message ?: code.publicDescription(),
                canRetryOffer = retry == IssuanceRetry.OFFER,
                bindingFailure = bindingFailure,
            ),
            storedCredentialIds = storedIds.toList(),
            deferredCredentials = deferredCredentials.toList(),
            failure = failure,
            signingApprovalRequired = retry == IssuanceRetry.SIGNING,
            storedTargets = storedTargets,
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

    private fun Throwable?.walletProviderFailureCode(): WalletIssuanceErrorCode? =
        when (this) {
            is WalletUnitRevokedException -> WalletIssuanceErrorCode.WALLET_UNIT_REVOKED
            is WalletProviderAuthenticationException -> WalletIssuanceErrorCode.AUTHORIZATION_FAILED
            else -> null
        }

    private fun WalletIssuanceErrorCode.publicDescription(): String = when (this) {
        WalletIssuanceErrorCode.INVALID_SESSION -> "The issuance session is unknown, expired, or already consumed."
        WalletIssuanceErrorCode.INVALID_CALLBACK -> "This reply did not match. Keep the pending authorization for the correct callback."
        WalletIssuanceErrorCode.INVALID_INPUT -> "The issuance continuation input is incomplete or invalid."
        WalletIssuanceErrorCode.AUTHORIZATION_FAILED -> "Authorization for this issuance was rejected."
        WalletIssuanceErrorCode.ISSUER_METADATA -> "The issuer metadata is incomplete or inconsistent."
        WalletIssuanceErrorCode.ISSUER_RESPONSE -> "The issuer returned an invalid or unsuccessful response."
        WalletIssuanceErrorCode.NETWORK -> "The issuer could not be reached."
        WalletIssuanceErrorCode.REMOTE_OUTCOME_UNCERTAIN -> "The issuer may have processed this request. Check the wallet and contact the issuer before starting another exchange."
        WalletIssuanceErrorCode.STORAGE_OUTCOME_UNCERTAIN -> "Saving this credential batch is still in progress or was interrupted. Another writer cannot safely take over automatically."
        WalletIssuanceErrorCode.CRYPTO -> "The selected holder key could not create the required proof."
        WalletIssuanceErrorCode.STORAGE -> "The issued credential could not be stored."
        WalletIssuanceErrorCode.PROTOCOL -> "The issuance response did not satisfy OpenID4VCI 1.0 requirements."
        WalletIssuanceErrorCode.ISSUER_NOT_TRUSTED -> "The credential issuer is not trusted."
        WalletIssuanceErrorCode.ISSUER_TRUST_UNAVAILABLE -> "The configured trust source could not verify the issuer."
        WalletIssuanceErrorCode.WALLET_UNIT_REVOKED -> "Your wallet provider has deactivated this wallet on this device. Contact your wallet provider for help setting it up again."
    }

    private fun IssuerNotTrustedException.errorCode(): WalletIssuanceErrorCode =
        if (trustSourceUnavailable) WalletIssuanceErrorCode.ISSUER_TRUST_UNAVAILABLE else WalletIssuanceErrorCode.ISSUER_NOT_TRUSTED

    private fun nowEpochMilliseconds(): Long = now().toEpochMilliseconds()

    internal data class AuthorizationState(
        val public: WalletIssuanceAuthorization,
        val pkce: PKCEManager.PKCEData,
    )

    internal data class ActiveSession(
        var requiresReceiptTrust: Boolean,
        var requiresKeyAttestationResolver: Boolean,
        var dedicatedAuthorizationServer: String? = null,
        val public: WalletIssuanceSession,
        val request: WalletIssuanceOfferRequest,
        var clientId: String?,
        var redirectUri: String?,
        val resolved: ResolvedSessionOffer,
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
        fun acceptedCredentials(): List<PreparedCredential>? = selections?.map { resolved ->
            // Keep an explicit review reproducible even when a DID was selected automatically.
            val bindings = resolved.selection.holderBindings.mapIndexed { index, holder ->
                val bound = resolved.bindings[index]
                val did = if (reviewedSelections == null) bound.did else holder.did
                holder.copy(keyId = bound.material.keyId, did = did)
            }
            PreparedCredential(resolved.selection.copy(holderBindings = bindings), resolved.generatedForOffer)
        }

        val persistable: Boolean get() = keyMaterial.keyReference != null
    }

    internal sealed interface DeferredContent {
        data object Polling : DeferredContent
        data class Remote(val request: DeferredRequest) : DeferredContent
        data class Received(val credentials: List<StoredCredential>) : DeferredContent {
            init { require(credentials.isNotEmpty()) }
        }
    }

    internal data class DeferredRecord(
        val requiresReceiptTrust: Boolean,
        val content: DeferredContent,
        /** A remote claim cannot be replayed; a received claim cannot be stolen by another writer. */
        val claimed: Boolean = false,
        var persistedSnapshot: WalletIssuanceSessionRecord? = null,
        // A failed checkpoint can leave a valid predecessor for compare-and-set while only memory has the latest reply.
        var checkpointed: Boolean = false,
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
            require(content != DeferredContent.Polling || claimed)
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

    @Serializable
    internal enum class SessionState { AWAITING_ACCEPTANCE, AWAITING_CALLBACK, PROCESSING, AWAITING_SIGNATURE, AWAITING_DELIVERY }

    private companion object {
        const val MISSING_RECEIPT_TRUST = "Reopen this wallet with issuer receipt authorities before continuing issuance."
        const val PROCESSING_MARKER = """{"state":"PROCESSING"}"""
        const val MAX_ACTIVE_SESSIONS = 32
        const val ACTIVE_RECORD_PREFIX = "active:"
        const val DEFERRED_RECORD_PREFIX = "deferred:"

        fun activeRecordId(sessionId: String): String = "$ACTIVE_RECORD_PREFIX$sessionId"
        fun deferredRecordId(id: String): String = "$DEFERRED_RECORD_PREFIX$id"
    }
}
