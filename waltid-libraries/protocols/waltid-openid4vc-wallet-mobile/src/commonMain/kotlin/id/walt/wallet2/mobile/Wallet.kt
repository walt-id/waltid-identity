@file:OptIn(id.walt.wallet2.handlers.WalletIssuanceIntegrationApi::class)

package id.walt.wallet2.mobile

import id.walt.wallet2.data.HolderDidPolicy
import id.walt.wallet2.handlers.WalletIssuanceReviewState
import id.walt.wallet2.mobile.history.integrityChecked

import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportFactory
import id.walt.openid4vp.clientidprefix.prefixes.Unsupported
import id.walt.wallet2.consent.PaymentConsentPolicy
import id.walt.wallet2.consent.PaymentConsentResolver
import id.walt.wallet2.data.Wallet as CoreWallet
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.WalletDidIndex
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.data.WalletSessionEvent
import id.walt.wallet2.handlers.PresentationPreviewHandle as CorePresentationPreviewHandle
import id.walt.wallet2.handlers.PreviewDcApiPresentationRequest
import id.walt.wallet2.handlers.PreviewPresentationRequest
import id.walt.wallet2.handlers.RejectPresentationRequest
import id.walt.wallet2.handlers.SubmitDcApiPresentationRequest
import id.walt.wallet2.handlers.SubmitPresentationRequest
import id.walt.wallet2.handlers.WalletIssuanceAuthorization
import id.walt.wallet2.handlers.WalletIssuanceAuthorizationCallback
import id.walt.wallet2.handlers.WalletIssuanceContinuation
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceReceipt
import id.walt.wallet2.handlers.WalletIssuanceSigningReview
import id.walt.wallet2.handlers.WalletIssuanceSessionService
import id.walt.wallet2.handlers.WalletIssuanceSessionState
import id.walt.wallet2.handlers.WalletIssuanceSessionStore
import id.walt.wallet2.handlers.WalletPresentationHandler
import id.walt.wallet2.mobile.presentation.NativeScaPresentationAuthorizer
import id.walt.wallet2.handlers.IssuanceOfferState
import id.walt.wallet2.issuance.CredentialReceiptTrust
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenanceEnrollment
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenancePreference
import id.walt.wallet2.mobile.migration.*
import id.walt.wallet2.history.*
import kotlinx.coroutines.sync.withLock
import kotlinx.io.Source
import kotlinx.io.Sink
import id.walt.wallet2.mobile.credentials.CredentialWithStatus
import id.walt.wallet2.mobile.credentials.StatusMaintenanceEnrollmentStore
import id.walt.wallet2.mobile.credentials.WalletCredential
import id.walt.wallet2.mobile.credentials.managedCredentialStatusTrustPolicy
import id.walt.wallet2.mobile.credentials.toWalletCredential
import id.walt.wallet2.mobile.digitalcredentials.AnnexCParsedRequest
import id.walt.wallet2.mobile.digitalcredentials.AnnexCPreview
import id.walt.wallet2.mobile.digitalcredentials.AnnexCReaderPolicy
import id.walt.wallet2.mobile.digitalcredentials.AnnexCRequest
import id.walt.wallet2.mobile.digitalcredentials.AnnexCSubmission
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationResult
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialCapabilities
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialPreview
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequest
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequestInfo
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialResponse
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialReview
import id.walt.wallet2.mobile.digitalcredentials.pickerCoversDisclosure
import id.walt.wallet2.mobile.digitalcredentials.AnnexCPresentationEngine
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistration
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.digitalcredentials.DisabledCredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.selectedRegistryCredentials
import id.walt.wallet2.mobile.digitalcredentials.snapshot as snapshotAnnexC
import id.walt.wallet2.mobile.digitalcredentials.orderedIds
import id.walt.wallet2.mobile.credentials.CredentialSummary
import id.walt.wallet2.data.readCredentialSummaries
import id.walt.wallet2.mobile.credentials.toSummary
import kotlin.coroutines.EmptyCoroutineContext
import id.walt.wallet2.mobile.digitalcredentials.toDigitalCredentialResponse
import id.walt.wallet2.mobile.digitalcredentials.toDigitalCredentialPreview
import id.walt.wallet2.mobile.identity.SigningIdentityManager
import id.walt.wallet2.mobile.identity.WalletKeyType
import id.walt.wallet2.mobile.issuance.DeferredIssuanceId
import id.walt.wallet2.mobile.issuance.IssuanceAuthorizationId
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
import id.walt.wallet2.mobile.issuance.IssuanceCredentialSelection
import id.walt.wallet2.mobile.issuance.IssuanceHolderBinding
import id.walt.wallet2.mobile.issuance.IssuanceHolders
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.issuance.IssuanceSessionId
import id.walt.wallet2.mobile.issuance.IssuanceKeys
import id.walt.wallet2.mobile.issuance.IssuanceProviders
import id.walt.wallet2.mobile.issuance.KeyAttestationDecision
import id.walt.wallet2.mobile.issuance.WalletAttestationConfig
import id.walt.wallet2.mobile.issuance.WalletProviderConfig
import id.walt.wallet2.mobile.presentation.PresentationErrorCode
import id.walt.wallet2.mobile.presentation.PresentationPreviewHandle
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationResult
import id.walt.wallet2.mobile.presentation.PresentationReview
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import id.walt.wallet2.mobile.presentation.PresentationConfiguration
import id.walt.wallet2.mobile.presentation.toPresentationResult
import id.walt.wallet2.mobile.presentation.toPresentationPreviewResult
import id.walt.wallet2.mobile.proximity.ProximityCapabilities
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import id.walt.wallet2.mobile.proximity.ProximityCoordinator
import id.walt.wallet2.mobile.proximity.ProximitySession
import id.walt.wallet2.mobile.proximity.snapshot
import id.walt.wallet2.persistence.keys.PolicyAwareWalletKeyStore
import id.walt.wallet2.status.CredentialStatusRefreshMode
import id.walt.wallet2.status.CredentialStatusRefreshResult
import id.walt.wallet2.status.WalletCredentialReference
import id.walt.wallet2.status.WalletCredentialStatusService
import id.walt.wallet2.status.WalletCredentialStatusSnapshot
import id.walt.wallet2.status.reviewGuard
import id.waltid.openid4vci.wallet.attestation.WalletAttestationProvider
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import id.waltid.openid4vci.wallet.oauth.ClientConfiguration
import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import io.ktor.client.HttpClient
import io.ktor.http.Url
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Android and iOS facade for the walt.id wallet SDK.
 *
 * Use the platform Wallet.open function to open instances with the correct platform storage, key provider,
 * and SQLDelight driver. The facade keeps the public mobile API intentionally small while delegating
 * protocol work to the core wallet handlers.
 */
public class Wallet internal constructor(
    walletId: String,
    private val keyStore: PolicyAwareWalletKeyStore,
    private val didStore: WalletDidStore,
    private val credentialStore: WalletCredentialStore,
    automaticHolderDid: (suspend () -> String?)? = null,
    private val issuanceSessionStore: WalletIssuanceSessionStore? = null,
    private val runKeyUseAuthorizationPreflight: suspend (WalletKeyType, KeyUseAuthorizationPolicy) -> KeyUseAuthorizationSupport =
        { _, _ -> error("This Wallet does not support key-use authorization preflight") },
    private val defaultKeyUseAuthorizationPolicy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.BiometricCurrentSet,
    private val generateAndPersistHolderKey: suspend (WalletKeyType, KeyUseAuthorizationPolicy) -> id.walt.crypto2.keys.Key =
        { _, _ -> error("Holder key creation requires a wallet opened with Wallet.open") },
    attestationConfig: WalletAttestationConfig? = null,
    attestationProvider: WalletAttestationProvider? = null,
    walletProvider: (() -> WalletProviderConfig?)? = null,
    keyAttestation: (suspend (String) -> KeyAttestationDecision)? = null,
    private val preferredLocales: List<String> = emptyList(),
    receiptTrust: CredentialReceiptTrust? = null,
    private val presentation: PresentationConfiguration = PresentationConfiguration(),
    private val credentialIssuerMetadataTrustResolver: CredentialIssuerMetadataTrustResolver? = null,
    credentialRegistry: CredentialRegistry = DisabledCredentialRegistry(),
    private val registrationProjection: RegistryProjection = RegistryProjection.Full,
    private val annexCReaderPolicy: AnnexCReaderPolicy? = null,
    onDigitalCredentialRegistryChanged: suspend () -> Unit = {},
    private val persistenceOwner: WalletPersistenceOwner? = null,
    private val deleteLocalPersistence: suspend () -> Unit = {},
    private val statusMaintenance: StatusMaintenanceEnrollmentStore? = null,
    private val managedCredentialStatus: Boolean = false,
    private val proximityTransportFactory: BleProximityTransportFactory? = null,
    private val proximityNfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
    private val proximityWifiAwareTransportFactory: WifiAwareProximityTransportFactory? = null,
    /**
     * Issuance transport override. The configured iOS engine disables Foundation response caching.
     * A supplied client must also prevent automatic caching of sensitive issuance responses.
     */
    private val issuanceHttpClient: HttpClient? = null,
    private val developmentHttpOrigins: Set<String> = emptySet(),
    private val scaAuthorizer: NativeScaPresentationAuthorizer? = null,
    paymentMetadataHttpClient: HttpClient? = null,
    private val migrationStore: WalletMigration? = null,
    private val receiptKey: (suspend () -> id.walt.crypto2.keys.Key)? = null,
    createSigningIdentityManager: ((WalletLifecycle, suspend () -> Unit) -> SigningIdentityManager)? = null,
) {
    private val transactionProfilesMutex = Mutex()
    private var loadedPresentation = presentation.takeIf { it.transactionDataProfilesLoader == null }

    private suspend fun transactionPresentation(): PresentationConfiguration = transactionProfilesMutex.withLock {
        loadedPresentation ?: PresentationConfiguration(
            verifierTrust = presentation.verifierTrust,
            transactionDataProfiles = requireNotNull(presentation.transactionDataProfilesLoader).invoke(),
            paymentCredentialIssuers = presentation.paymentCredentialIssuers,
        ).also { loadedPresentation = it }
    }

    /** Platform entry point for opening persistent wallets. */
    public companion object {}

    /**
     * Live progress across all issuance and presentation operations on this wallet. Collection
     * ends on close. A new collector gets no history. A slow collector can miss older events.
     *
     * Events have no operation ID. Use the call result for the outcome, re-read stored records
     * after interruption and obtain confirmation from the verifier when delivery matters.
     */
    public val events: Flow<WalletEvent>
        get() = lifecycle.observe(eventStream)

    /** Reviews the wallet inventory before the holder chooses which credential values may leave the wallet. */
    public suspend fun reviewMigrationExport(): MigrationExportReview = lifecycle.use { retainedHistory.integrityChecked { migration.reviewExport(this) } }

    /**
     * Exports only the transaction log as an encrypted TS10 section 4.1 array.
     * The [passphrase] must encode to 16–128 UTF-8 bytes.
     */
    public suspend fun exportTransactionLog(passphrase: CharArray, destination: Sink): Unit =
        lifecycle.use { retainedHistory.integrityChecked { migration.exportHistory(passphrase, destination) } }

    /** Authenticates the complete document and creates a wallet-owned, single-use review. */
    public suspend fun previewMigrationImport(source: Source, passphrase: CharArray): MigrationImportReview =
        lifecycle.use { migration.preview(this, source, passphrase) }

    /** Reopens durable, unfinished restores after restart. */
    public suspend fun pendingMigrationRestores(): List<MigrationRestore> = lifecycle.use {
        recoverMigration()
        migration.pending(this)
    }

    internal val retainedHistory get() = migration.log

    /**
     * Lists transactions in reverse order of addition. Restoring an older transaction puts it above
     * earlier additions without changing its recorded time. Reuse a cursor only with this wallet and
     * filter. The limit is 1 to 100. Call [historyEntry] to inspect the selected decision.
     */
    public suspend fun historyPage(type: String? = null, cursor: String? = null, limit: Int = 50): HistorySummaryPage =
        lifecycle.use {
            val page = retainedHistory.integrityChecked { retainedHistory.page(type, cursor, limit) }
            HistorySummaryPage(page.entries.map { it.summary() }, page.nextCursor)
        }

    /** Reads the recorded decision offline, or returns null if the entry is gone. */
    public suspend fun historyEntry(id: String): HistoryEntry? = lifecycle.use { retainedHistory.integrityChecked { retainedHistory.get(id) } }

    /** Returns the IDs of linked copies still present. [historyCredential] checks again when opening one. */
    public suspend fun availableHistoryCredentialIds(entryId: String): Set<String> = withCredentialReads {
        val links = retainedHistory.integrityChecked { retainedHistory.get(entryId) }?.links ?: return@withCredentialReads emptySet()
        accessCredentialStore {
            links.credentialIds.filterTo(mutableSetOf()) { id -> credentialStore.getCredential(id)?.let(links::matches) == true }
        }
    }

    /**
     * Opens the exact copy linked to a transaction. Returns null when the entry or credential
     * is gone, the copy has changed, or the source wallet did not supply a local link.
     */
    public suspend fun historyCredential(entryId: String, credentialId: String): CredentialWithStatus? = withCredentialReads {
        val links = retainedHistory.integrityChecked { retainedHistory.get(entryId) }?.links
        if (links == null || credentialId !in links.credentialIds) return@withCredentialReads null
        accessCredentialStore { wallet.credentialStatuses().readCredential(credentialId) }
            ?.takeIf { links.matches(it.credential) }
            ?.let { CredentialWithStatus(it.credential.toWalletCredential(), it.status, it.evaluatedAt) }
    }

    private suspend fun <R : Any> eraseHistory(id: String?, erase: suspend () -> R): R =
        WalletPresentationHandler.eraseInactiveHistory(wallet, id, erase)
            ?: throw WalletStorageInUseException("Finish or dismiss the active sharing request before deleting its history.")

    /**
     * Erases one entry and prevents reimport into this wallet. Returns false if the entry was absent.
     * [WalletFailure.storageInUse] means the holder must finish or dismiss the active request first.
     */
    public suspend fun purgeHistoryEntry(id: String): Boolean = lifecycle.use {
        eraseHistory(id) { retainedHistory.purge(id) }
    }

    private val reportMutex = kotlinx.coroutines.sync.Mutex()

    /** Checks local integrity before signing. The user chooses the recipient after reviewing the receipt. */
    public suspend fun prepareHistoryReport(id: String): WalletReceipt = lifecycle.use {
        reportMutex.withLock {
            val entry = requireNotNull(retainedHistory.integrityChecked { retainedHistory.get(id) }) { "History entry unavailable" }
            require(entry.reportable)
            val receipt = WalletReceiptSigner.sign(entry, requireNotNull(receiptKey).invoke())
            val report = WalletHistoryEvent(id = receipt.reportId, type = "DPAReport", facts = HistoryFacts(HistoryOutcome.Prepared),
                links = HistoryLinks(relatedId = id))
            retainedHistory.integrityChecked { migration.log.recordPreparedReport(entry, report) }
            receipt
        }
    }

    /** Creates or opens the protected receipt key for explicit public-key enrollment. */
    public suspend fun enrollReceiptVerificationKey(): kotlinx.serialization.json.JsonObject = lifecycle.use {
        reportMutex.withLock { WalletReceiptSigner.publicVerificationKey(requireNotNull(receiptKey).invoke()) }
    }

    /** Records an explicitly initiated OS handoff or an observed cancellation. Neither establishes DPA delivery. */
    public suspend fun recordReportHandoff(reportId: String, handoff: ReportHandoff): Unit = lifecycle.use {
        reportMutex.withLock {
            val current = requireNotNull(migration.log.get(reportId))
            require(current.type == "DPAReport" && current.provenance == HistoryProvenance.Wallet)
            val facts = requireNotNull(current.facts)
            val outcome = when (handoff) {
                ReportHandoff.Started -> HistoryOutcome.HandoffStarted
                ReportHandoff.Cancelled -> HistoryOutcome.Cancelled
            }
            if (facts.outcome == outcome) return@withLock
            require(facts.outcome == HistoryOutcome.Prepared || (handoff == ReportHandoff.Cancelled && facts.outcome == HistoryOutcome.HandoffStarted))
            migration.log.record(WalletHistoryEvent(current.id, kotlin.time.Instant.parse(requireNotNull(current.time)),
                current.type, facts.copy(outcome = outcome), current.links))
        }
    }

    /** Erases all history, including security incidents. Finish active sharing requests first. */
    public suspend fun purgeTransactionHistory(): Unit = lifecycle.use {
        eraseHistory(null) { retainedHistory.purgeAll() }
    }

    /** Signing identity creation, backup and restoration; recovery integrations are explicitly configured. */
    public val signingIdentity: SigningIdentityManager
        get() = checkNotNull(signingIdentityManager) { "Identity lifecycle requires a wallet opened with Wallet.open" }

    /**
     * Collect local status now and as evidence, refresh activity or freshness changes. A slow collector
     * can miss intermediate snapshots. No issuer request runs on collection. After external writes call
     * [invalidateCredentialStatusSnapshot]. Cancel on lock. Close ends observation. After a read failure,
     * show unavailable status and start a new collection when the wallet is readable again.
     */
    public val credentialStatuses: Flow<WalletCredentialStatusSnapshot>
        get() = lifecycle.observe(statusUpdates).conflate()

    /**
     * Last presentation replacement or withdrawal result, or null before the first attempt.
     * Credential storage commits first. Retry [refreshDigitalCredentialRegistration] to rebuild the projection.
     * The completed replacement is published before creation-option registration or host notification.
     * Cancelling either later operation preserves that result. The StateFlow retains its last value after
     * close. The host owns and cancels its collection.
     */
    public val digitalCredentialRegistration: StateFlow<CredentialRegistrationResult?>
        get() = registration.state

    /**
     * Checks the selected QR, NFC, Bluetooth and Wi-Fi Aware routes without starting a presentation
     * or requesting permissions. Unselected radios can remain unchecked. Inspect complete route
     * readiness and host remediation before choosing a fallback.
     */
    public suspend fun proximityPresentationCapabilities(
        configuration: ProximityConfiguration = ProximityConfiguration(),
    ): ProximityCapabilities = lifecycle.use {
        proximityCoordinator.capabilities(configuration)
    }

    /**
     * Starts one single-use in-person presentation session.
     *
     * Only one proximity session may be active for this wallet. A second start fails before any
     * transaction material or radio resource is created. Observe the returned session's state
     * for review and remediation. Await close even after a terminal state before starting another
     * session. Inspect delivery for previous handoffs and interrupted sends.
     * See [Proximity sharing](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing).
     */
    public suspend fun startProximityPresentation(
        configuration: ProximityConfiguration = ProximityConfiguration(),
    ): ProximitySession = lifecycle.use {
        proximityCoordinator.start(configuration)
    }

    /**
     * Creates additional holder keys after [signingIdentity] is active. Initialize or restore it first.
     * Request at least one key. Set [didMethod] to register a DID for each key. Defaults use P-256 and the wallet's
     * key-use policy. Keep the returned bindings for [IssuanceHolders.Existing]. These keys stay in
     * the wallet even if the holder declines an offer. To defer creation until acceptance, use
     * [IssuanceHolders.NewKeys].
     */
    public suspend fun createIssuanceHolderKeys(
        count: Int,
        keyType: WalletKeyType? = null,
        didMethod: String? = null,
        keyUseAuthorizationPolicy: KeyUseAuthorizationPolicy? = null,
    ): List<IssuanceHolderBinding> = lifecycle.use {
        issuanceKeys.create(count, keyType, didMethod, keyUseAuthorizationPolicy ?: defaultKeyUseAuthorizationPolicy)
    }

    /**
     * Checks an additional key using the requested algorithm, generic platform defaults and the wallet
     * authorization unless overridden. Platform checks can create a temporary probe key. Success cannot
     * predict holder approval. For the managed P-256 identity, use [SigningIdentityManager.creationOptions]
     * to include its authorization, hardware, attestation and recovery requirements.
     */
    public suspend fun keyUseAuthorizationPreflight(
        keyType: WalletKeyType = WalletKeyType.secp256r1,
        keyUseAuthorizationPolicy: KeyUseAuthorizationPolicy = defaultKeyUseAuthorizationPolicy,
    ): KeyUseAuthorizationSupport = lifecycle.use {
        runKeyUseAuthorizationPreflight(keyType, keyUseAuthorizationPolicy)
    }

    /**
     * Resolves an offer and starts a bound OpenID4VCI 1.0 issuance session.
     *
     * Discovery can contact the offer host, credential issuer and candidate authorization servers before
     * confirmation. The wallet requires HTTPS by default. No grant is redeemed at this step.
     * A failed fetch or decode leaves no offer to decline. If the caller cancels while discovery
     * is suspended, propagate cancellation. Decline a retained offer with [cancelIssuance].
     * Keep offers and exception details private. Leave HTTP logging and `io.ktor.client` trace
     * logging off for real offers. Transport traces can include the full URL.
     *
     * @throws kotlinx.coroutines.CancellationException if discovery is cancelled.
     * @throws Exception if input, metadata, transport, keys or local storage prevent starting a session.
     * @param request Offer and holder-binding settings used for discovery.
     * @return The retained offer to review. A usable browser grant takes priority when both grants are offered.
     * With no declared grants the wallet tries browser authorization. Review expires after ten minutes.
     * Starting new offers can evict earlier idle sessions at the 32-session limit.
     */
    public suspend fun startIssuance(request: IssuanceRequest): IssuanceSession = lifecycle.use {
        startUnlinkedIssuance(request).also { migrationStore?.correlateVisit(it) }
    }

    internal suspend fun startUnlinkedIssuance(request: IssuanceRequest): IssuanceSession =
        IssuanceSession.from(issuanceSessions.startOffer(issuanceKeys.offerRequest(request), preferredLocales), this)

    /**
     * Reopens an offer awaiting acceptance in this wallet, including after restart. Null means there
     * is no offer to accept under this ID. A failed read can be tried again. If [WalletFailure.classify]
     * reports [WalletFailure.issuanceOutcomeUncertain], another operation owns the offer or its
     * result is unknown. If acceptance already began, check [pendingIssuanceSigning],
     * [listDeferredIssuance] and stored credentials before retrying.
     */
    public suspend fun resumeIssuance(id: IssuanceSessionId): IssuanceSession? = lifecycle.use {
        issuanceSessions.reviewOffer(id.value)?.let { IssuanceSession.from(it, this) }
    }

    /** Restores the issuer and remaining targets for fresh approval, or null if no signing is pending. */
    public suspend fun pendingIssuanceSigning(id: IssuanceSessionId): WalletIssuanceSigningReview? = lifecycle.use {
        localSessions.pendingSigning(id.value)
    }

    /**
     * Validates and consumes a browser callback bound to an authorization-code session.
     *
     * The callback target, OAuth state, authorization code, PKCE verifier, issuer metadata, and
     * selected holder key are all taken from or checked against the authoritative session record.
     * Pass the original callback URI and the authorization ID saved before browser launch.
     * Route by the single decoded state to the original wallet. Keep this mapping private until the
     * return is consumed, cancelled or expires. INVALID_CALLBACK leaves it pending. A matching
     * access_denied consumes it and returns cancellation. Inspect stored and pending work even on failure.
     * See [browser return routing](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials#configure-browser-returns).
     */
    public suspend fun completeAuthorization(
        id: IssuanceAuthorizationId,
        callbackUri: String,
    ): WalletIssuanceOutcome = lifecycle.use {
        issuanceSessions.continueAuthorization(
            WalletIssuanceAuthorizationCallback(sessionId = id.value, callbackUri = callbackUri),
        ).alsoRefreshDigitalCredentialRegistration()
    }

    /** Approves only outstanding proofs with the selections and holder keys accepted before the token exchange. */
    public suspend fun retryIssuanceSigning(sessionId: IssuanceSessionId): WalletIssuanceOutcome = lifecycle.use {
        issuanceSessions.retrySigning(sessionId.value).alsoRefreshDigitalCredentialRegistration()
    }

    /** Declines outstanding signing and preserves credentials already delivered or deferred by the issuer. */
    public suspend fun declineIssuanceSigning(sessionId: IssuanceSessionId): WalletIssuanceOutcome = lifecycle.use {
        localSessions.declineSigning(sessionId.value)
    }

    /**
     * Cancels an offer awaiting acceptance or browser return. A stale cancellation cannot remove
     * a signing decision or a pending delivery. Check the result before clearing the saved handle.
     * Use [declineIssuanceSigning] for signing and [discardDeferredIssuance] only for explicit removal.
     */
    public suspend fun cancelIssuance(sessionId: IssuanceSessionId): WalletIssuanceOutcome = lifecycle.use {
        localSessions.cancelOffer(sessionId.value)
    }

    /**
     * Permanently abandons one pending delivery in this wallet. Confirm with the holder first.
     * This can erase the only copy of a received credential awaiting local storage. Credentials
     * already stored remain in the wallet. No message is sent to the issuer.
     *
     * @param id Wallet-local delivery selected from [listDeferredIssuance]. An absent ID has no effect.
     * @throws IllegalStateException if the delivery is in progress, uncertain or changes during removal.
     */
    public suspend fun discardDeferredIssuance(id: DeferredIssuanceId): Unit = lifecycle.use {
        localSessions.discardDeferred(id.value)
    }

    /**
     * Reads the last known grant result and results of separately resumed deliveries for [sessionId].
     * Reopen the same wallet after interruption. This lookup never contacts the issuer, requests a
     * signature or retries a save. An empty list can mean that an attempt was never recorded or expired.
     *
     * The encrypted store keeps each result for 24 hours from its last update. Use stored IDs to find
     * local cards and compare pending IDs with [listDeferredIssuance]. An unconfirmed request may have
     * reached the issuer. Check with the issuer before trying another exchange.
     */
    public suspend fun recentIssuanceResults(sessionId: IssuanceSessionId): List<WalletIssuanceReceipt> =
        lifecycle.use { localSessions.recentResults(sessionId.value) }

    /**
     * Lists this wallet's outstanding deliveries without contacting the issuer. Match each to its
     * original review by wallet and offer session. If `retention.persisted` is false, keep this
     * wallet open. Its latest progress may be lost on close. Refresh after each attempted resume.
     */
    public suspend fun listDeferredIssuance(): List<WalletIssuanceContinuation> = lifecycle.use {
        localSessions.listIssuanceContinuations()
    }

    /**
     * Your app schedules collection with the wallet-local delivery ID and the latest `intervalSeconds`.
     * Opening the wallet and listing deliveries never poll. An early poll returns the remaining wait.
     * A pending local save skips collection and can notify the issuer only without interactive signing.
     * After a migration save, the wallet can request the remaining datasets under the original approval.
     * Supplying receipt verification on resume makes it required for later attempts, even on an early poll.
     * See [delivery recovery](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials#resume-deferred-issuance).
     */
    public suspend fun resumeDeferredIssuance(
        id: DeferredIssuanceId,
    ): WalletIssuanceOutcome = lifecycle.use {
        localSessions.resumeDeferred(id.value).alsoRefreshDigitalCredentialRegistration()
    }

    /**
     * Loads every full record. Use [credentialSummaries] for lists or [credentialWithStatus] for details.
     *
     * @return Credential entries, including display JSON, ordered by the underlying credential store.
     */
    public suspend fun credentials(): List<WalletCredential> = withCredentialReads {
        accessCredentialStore { wallet.streamAllCredentials().map { it.toWalletCredential() }.toList() }
    }

    /**
     * Lists wallet-local rows in store order. Call [CredentialSummary.display] to label one offline.
     * The managed store reads display fields without loading signed payloads. Custom stores
     * without a summary index enumerate full records. Run blocking stores off the UI thread.
     * An unreadable row can fail the list. Preserve the store and retry after repairing access. Use [credentialWithStatus] for a known ID.
     * See [list and detail examples](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk#list-credentials-and-open-a-detail).
     */
    public suspend fun credentialSummaries(): List<CredentialSummary> = lifecycle.use {
        accessCredentialStore { credentialStore.readCredentialSummaries() }.map { it.toSummary() }
    }

    /**
     * Reads one full credential with locally evaluated status. Use an ID from this wallet. A missing row
     * returns null. Reload the list in that case. A storage or decoding failure throws. No issuer is contacted.
     */
    public suspend fun credentialWithStatus(credentialId: String): CredentialWithStatus? = withCredentialReads {
        accessCredentialStore { wallet.credentialStatuses().readCredential(credentialId) }?.let { read ->
            CredentialWithStatus(read.credential.toWalletCredential(), read.status, read.evaluatedAt)
        }
    }

    /**
     * Reads all full records and evaluates local status for each. A read failure can fail the list.
     * Use [credentialWithStatus] for one detail or [credentials] when status is unnecessary.
     */
    public suspend fun credentialsWithStatus(): List<CredentialWithStatus> = withCredentialReads {
        accessCredentialStore { wallet.readCredentialsWithStatus() }.map { read ->
            CredentialWithStatus(read.credential.toWalletCredential(), read.status, read.evaluatedAt)
        }
    }

    /**
     * Checks stored references using the built-in mobile resolver. Omit [credentialIds] for all rows.
     * Repeated IDs collapse. [mode] normally skips fresh or ineligible records. Force asks for network
     * revalidation on eligible work and can share an active request. Server limits still apply.
     *
     * Match results by reference, regardless of order. A completed attempt can contain failed checks.
     * Use [credentialStatusSnapshot] to display evaluated evidence, including after interruption. Retry
     * deferred work later and reload removed rows. The pass allows 100 attempts and a cooperative
     * 30-second budget. Inventory and storage work can take longer. The app owns scheduling.
     * See [refresh and recovery](https://docs.walt.id/community-stack/mobile-wallet/check-credential-status).
     *
     * @throws IllegalArgumentException for an empty explicit selection, a blank ID or any ID missing
     * when selected. Selection finishes before network work starts.
     */
    public suspend fun refreshCredentialStatuses(
        credentialIds: List<String>? = null,
        mode: CredentialStatusRefreshMode = CredentialStatusRefreshMode.IF_DUE,
    ): List<CredentialStatusRefreshResult> {
        val service = lifecycle.use { wallet.credentialStatuses() }
        require(credentialIds == null || credentialIds.isNotEmpty())
        return service.refresh(credentialIds?.mapTo(mutableSetOf()) { WalletCredentialReference(0, it) }, mode)
    }

    /**
     * Evaluates local evidence at read time, including notices and the next useful refresh time.
     * Can reconcile a previously displayed notice acknowledgement with storage. Makes no issuer request.
     * If reading fails, withhold any earlier clear indicator until a current assessment is available.
     */
    public suspend fun credentialStatusSnapshot(): WalletCredentialStatusSnapshot = withCredentialReads {
        accessCredentialStore { wallet.credentialStatuses().snapshot() }
    }

    /**
     * Dismisses only the [version] displayed for [credentialId]. A missing or superseded notice is
     * unchanged. Read [credentialStatusSnapshot] again for a newer notice. Evidence remains available.
     */
    public suspend fun acknowledgeCredentialStatusNotice(credentialId: String, version: String): Unit = lifecycle.use {
        val reference = WalletCredentialReference(0, credentialId)
        accessCredentialStore { wallet.credentialStatuses().acknowledgeNotice(reference, version) }
    }

    /**
     * Signals active [credentialStatuses] collectors to reread after external writes. Returns before
     * the next emission. Use [credentialStatusSnapshot] for an immediate local read, including on unlock.
     */
    public suspend fun invalidateCredentialStatusSnapshot(): Unit = lifecycle.use {
        wallet.notifyCredentialStatusInventoryChanged()
    }

    /**
     * Reads this wallet's opt-in and current binding. Returns null when the configured store or
     * namespace cannot enroll. An eligible wallet with no grant can be off or paused. The app owns scheduling.
     */
    public suspend fun credentialStatusMaintenanceEnrollment(): CredentialStatusMaintenanceEnrollment? =
        lifecycle.use { statusMaintenance?.get() }

    /**
     * Reconciles maintenance with the host's automatic-check preference.
     * Disabling automatic checks retires the grant while preserving consent. Set [resumePaused]
     * only for an explicit re-enable. On startup a paused enrollment stays paused.
     */
    public suspend fun reconcileCredentialStatusMaintenance(
        automaticChecks: Boolean,
        resumePaused: Boolean = false,
    ): CredentialStatusMaintenanceEnrollment? = lifecycle.use { statusMaintenance?.reconcile(automaticChecks, resumePaused) }

    /**
     * Commits [preference] from an authorized foreground session. Returns null for an ineligible store
     * or namespace. Schedule only a non-null private binding. Opt-out and pause retire it. Re-enabling
     * after retirement creates a new grant. Reconcile app scheduling even after an interrupted call.
     * See [background checks](https://docs.walt.id/community-stack/mobile-wallet/check-credential-status#schedule-background-status-checks).
     */
    public suspend fun setCredentialStatusMaintenance(
        preference: CredentialStatusMaintenancePreference,
    ): CredentialStatusMaintenanceEnrollment? = lifecycle.use { statusMaintenance?.set(preference) }

    /**
     * Finish or cancel and join active operations first. Closing releases owned resources and
     * invalidates pending previews and reviews. Durable stores keep committed credentials and
     * checkpointed issuance. Check [listDeferredIssuance] first. If a delivery exists only in
     * memory or you cannot confirm persistence, keep this handle open to recover it.
     * The caller retains any supplied HTTP client. Preview again after reopening.
     *
     * Once admitted, close ends [events] and [credentialStatuses] observation and runs cleanup even if
     * the caller cancels. Cancel collectors of [digitalCredentialRegistration] in the host.
     * A completed close can be repeated. If cleanup fails after closing starts, retry [close] on the
     * same instance. Once closing starts, ordinary operations throw [WalletClosedException].
     *
     * @throws WalletStorageInUseException if an active operation prevents closing. The wallet stays open.
     */
    public suspend fun close(): Unit = lifecycle.close {
        stopWalletWork()
        closePersistence()
        persistenceOwner?.storageLease?.close()
    }

    /** Returns the native adapter's current runtime capability snapshot. */
    public fun digitalCredentialCapabilities(): DigitalCredentialCapabilities =
        registration.capabilities

    /**
     * Replaces presentation entries with eligible stored credentials. Registration is off by default.
     * Retry after a failed update or a change in receipt trust. A disabled handle returns
     * [CredentialRegistrationResult.Unavailable] without publishing or changing the last attempt.
     *
     * The built-in Android registry sends identifiers, types and claim paths to Credential Manager.
     * Matching scalar values and fetching remote artwork require separate explicit choices.
     * The result covers both presentation writes. Inspect [digitalCredentialCapabilities] after
     * refresh for partial success and the independent app-wide issuance advertisement.
     * The iOS adapter saves mdoc identifiers and types for the host to reconcile. Custom adapters
     * receive decoded claims, display text and artwork candidates. No adapter needs private keys.
     *
     * Adapter failures appear in the result and [digitalCredentialRegistration]. Reading the wallet
     * can throw. Refreshes and withdrawals serialize on this handle. On Android a submitted platform
     * write holds its place across process-local adapters until the provider callback finishes, even
     * after cancellation. A missing callback blocks further writes in that process.
     */
    public suspend fun refreshDigitalCredentialRegistration(): CredentialRegistrationResult = lifecycle.use {
        registration.refresh()
    }

    /**
     * Stops registration on this handle and requests removal of its presentation entries.
     * Credentials and app-wide issuance options are unchanged. Stop other publishers first and
     * persist the opt-out for future opens. Reopen with registration enabled to resume publication.
     *
     * With registration off, this still targets the built-in platform registry for this wallet.
     * To withdraw from a custom registry, supply that adapter. Retry a failed or interrupted removal.
     * [CredentialRegistrationResult.Applied] with zero entries confirms platform acceptance.
     * On iOS use the original App Group and reconcile the empty [CredentialRegistrationResult.ProjectionSaved]
     * with Identity Document Services. A saved projection alone cannot confirm removal.
     */
    public suspend fun withdrawDigitalCredentialRegistration(): CredentialRegistrationResult = lifecycle.use {
        registration.withdraw()
    }

    /**
     * Removes the local record and its managed status. Returns false for a miss. Either result can
     * trigger separate picker registration and host notification. The issuer credential and signing
     * identity survive. Coordinate replacements in custom stores.
     *
     * Cancellation or failure can follow removal. Reread the same ID in this wallet and confirm any
     * replacement before deleting again. Retry [refreshDigitalCredentialRegistration] independently
     * when enabled. The previous registration result can predate this operation.
     * See [recovery](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#manage-stored-credentials).
     */
    public suspend fun deleteCredential(credentialId: String): Boolean = lifecycle.use {
        val removed = accessCredentialStore {
            migrationStore?.deleteCredential(credentialId) ?: credentialStore.removeCredential(credentialId)
        }
        notifyCredentialInventoryChanged()
        return@use removed
    }

    /**
     * Resolves an OS-mediated OpenID4VP request and returns consent metadata without releasing a credential.
     * The caller-provided origin must already have been asserted by the platform adapter. For an
     * unsigned request, the returned [DigitalCredentialPreview.verifiedOrigin] is the
     * authenticated requester identity and [DigitalCredentialRequestInfo.clientId]
     * remains null because the untrusted request-supplied `client_id` is ignored. For a signed
     * request, [DigitalCredentialRequestInfo.clientId] is the authenticated Request
     * Object client identifier after signature verification using the verifier trust settings in
     * [WalletConfiguration.presentation].
     * Unsigned (`openid4vp-v1-unsigned`) and signed (`openid4vp-v1-signed`) Digital Credentials
     * requests are accepted. Multisigned is unsupported. Retain the preview on this handle for at
     * most ten minutes. It can be evicted earlier. Discard it on dismissal. After process loss or
     * reopening, ask the requester to start again.
     */
    public suspend fun previewDigitalCredentialPresentation(
        request: DigitalCredentialRequest,
    ): DigitalCredentialPreview = withCredentialReads {
        require(request.protocol != DigitalCredentialProtocols.ISO_MDOC_ANNEX_C) {
            "ISO 18013-7 Annex C requests use the dedicated Annex C facade"
        }
        val entries = request.selectedRegistryEntryIds.toList()
        val ownerId = wallet.id
        val selectedCredentialIds = wallet.selectedRegistryCredentials(entries, allowChangedVersion = true)
            ?.mapTo(linkedSetOf()) { it.id }

        val result = WalletPresentationHandler.previewDcApiPresentation(
            wallet = wallet,
            request = PreviewDcApiPresentationRequest(
                protocol = request.protocol,
                data = Json.parseToJsonElement(request.dataJson).jsonObject,
                origin = request.verifiedOrigin,
                // Empty means the platform supplied no credential restriction, and DCQL then matches
                // over the whole store. Platform adapters must fail closed when a selection was
                // expected but could not be resolved, because arriving here from a malformed
                // selection would silently widen the candidate set.
                eligibleCredentialIds = selectedCredentialIds,
            ),
            transactionDataTypeRegistry = { request ->
                if (request.transactionData.isNullOrEmpty()) TransactionDataTypeRegistry()
                else transactionPresentation().transactionRegistry
            },
            clientIdTrustConfiguration = presentation.verifierTrust,
            onEvent = ::emitSessionEvent,
            pickerCoversDisclosure = entries.singleOrNull()?.let { entryId ->
                { authorization, record, claims -> pickerCoversDisclosure(ownerId, entryId, authorization, record, claims, registrationProjection) }
            },
        )
        result.toDigitalCredentialPreview(request.protocol, preferredLocales, loadedPresentation?.transactionDataProfiles.orEmpty())
    }

    /**
     * Reviews one selection for a retained OpenID4VP Digital Credentials request without signing.
     * Use the platform-verified origin from the preview. Show the effective disclosure, transaction
     * details with their selected cards and advisories when [DigitalCredentialReview.requiresAppReview] is true or the platform
     * did not obtain matching consent. A change to the selection requires a new review.
     *
     * @param requestId Identifier returned by [previewDigitalCredentialPresentation] on this wallet.
     * @param selection Credentials and disclosures chosen from the preview.
     * @param did Holder DID, or null to follow the configured holder DID policy.
     */
    public suspend fun reviewDigitalCredentialPresentation(
        requestId: String,
        selection: PresentationSelection,
        did: String? = null,
    ): DigitalCredentialReview = withCredentialReads {
        DigitalCredentialReview(requestId, WalletPresentationHandler.retainDcApiPresentationReview(
            wallet,
            SubmitDcApiPresentationRequest(requestId, selection.coreCredentials(), selection.coreDisclosures(), did = did),
            paymentConsentPolicy,
        ), loadedPresentation?.transactionDataProfiles.orEmpty())
    }

    /** Cancels a retained DC API review, including an in-flight native authorization. */
    public suspend fun discardDigitalCredentialPreview(requestId: String): Unit = lifecycle.use {
        WalletPresentationHandler.discardDcApiPreview(wallet, requestId)
    }

    /**
     * Signs the latest confirmed review and returns a response for the platform to deliver.
     * A built-in payment always requires fresh biometric signing with the selected credential key.
     * Each payment attempt consumes its review. After a failed or cancelled attempt, obtain a new
     * review and decision if the preview is still open. Success consumes the preview.
     * If the disclosure or a status advisory changes, obtain a fresh review and decision.
     *
     * @throws id.walt.wallet2.handlers.PresentationReviewChangedException if the selection or identity
     * changed or a newer review superseded this one.
     * @throws id.walt.wallet2.status.CredentialStatusReviewChangedException if a selected advisory changed.
     */
    public suspend fun submitDigitalCredentialPresentation(
        review: DigitalCredentialReview,
    ): DigitalCredentialResponse = withCredentialReads {
        WalletPresentationHandler.submitReviewedDcApiPresentation(
            wallet, review.retained, (loadedPresentation?.transactionRegistry ?: TransactionDataTypeRegistry()), scaAuthorizer, ::emitSessionEvent,
        ).toDigitalCredentialResponse(review.requestId)
    }

    /**
     * Builds an OpenID4VP Digital Credentials error response for the host to return to the platform.
     * Use the request protocol and a supported wire error code such as `access_denied`.
     * This call neither sends a reply nor discards a retained preview.
     */
    public fun digitalCredentialErrorResponse(protocol: String, error: String): DigitalCredentialResponse =
        DcApiWallet.buildErrorResponse(
            protocol = DcApiRequestProtocol.fromValue(protocol),
            error = WalletPresentFunctionality2.OID4VPErrorCode.entries.firstOrNull { it.code == error }
                ?: throw IllegalArgumentException("Unsupported OpenID4VP error code"),
        ).toDigitalCredentialResponse()

    /**
     * Decodes a Base64URL Annex C `DeviceRequest` for display. Parsing alone establishes no reader
     * identity. Use [previewAnnexCPresentation] with the platform origin to obtain the review.
     */
    public fun parseAnnexCDeviceRequest(deviceRequestBase64Url: String): AnnexCParsedRequest =
        annexCEngine.parseDeviceRequest(deviceRequestBase64Url)

    /**
     * Reads an Annex C request out of a platform-neutral Digital Credentials request.
     *
     * Platforms that hand the wallet the whole request up front - Android Credential Manager - deliver
     * the raw `deviceRequest`/`encryptionInfo` pair inside [DigitalCredentialRequest.dataJson].
     * That envelope shape is Annex C's, so it is decoded here rather than in each platform adapter.
     * Apple's provider extension has no such envelope and constructs
     * [AnnexCRequest] from its parsed request instead.
     */
    public fun annexCRequest(request: DigitalCredentialRequest): AnnexCRequest =
        annexCEngine.annexCRequest(request)

    /**
     * Requires an explicit Annex C reader policy. Supply the platform-authenticated origin and
     * show the reader decision, each document requirement, value and stated retention intent.
     * On platforms that withhold the raw request, explain that the reader identity is unknown and
     * which readers the configured policy allows. Submit on this same open wallet. The preview
     * lives in memory for up to ten minutes and may be evicted earlier. On dismissal call
     * [discardAnnexCPreview]. After reopening or process loss obtain a fresh request and consent.
     */
    public suspend fun previewAnnexCPresentation(request: AnnexCRequest): AnnexCPreview {
        val captured = request.copy(
            parsedRequest = request.parsedRequest.snapshotAnnexC(),
            selectedRegistryEntryIds = request.selectedRegistryEntryIds.toList(),
        )
        return withCredentialReads { annexCEngine.preview(captured) }
    }

    /**
     * Discards an Annex C review on this wallet. A pending submission is cancelled and cannot
     * return a response. Dismiss the platform request separately. A completed signature or a
     * response already handed to the platform cannot be recalled.
     */
    public suspend fun discardAnnexCPreview(requestId: String): Unit = lifecycle.use {
        annexCEngine.discard(requestId)
    }

    /**
     * Performs [submitAnnexCPresentation] with an additional check against cached status. Map each
     * selected wallet credential ID to the `advisoryRevision` shown to the holder in [reviewedStatus].
     * This check makes no status request to the issuer.
     *
     * @throws id.walt.wallet2.status.CredentialStatusReviewChangedException if a selected advisory
     * no longer matches. This can happen after signing starts. Discard the preview and obtain
     * fresh consent on a new preview before submitting again.
     */
    public suspend fun submitStatusReviewedAnnexCPresentation(
        submission: AnnexCSubmission, reviewedStatus: Map<String, String>,
    ): DigitalCredentialResponse {
        val captured = submission.copy(selectedCredentialOptions = submission.selectedCredentialOptions.toList())
        val revisions = reviewedStatus.toMap()
        val guard = lifecycle.use { wallet.credentialStatuses().reviewGuard(captured.selectedCredentialOptions.mapTo(mutableSetOf()) { it.credentialId }, revisions) }
        guard.check()
        return withContext(guard) { withCredentialReads { annexCEngine.submit(captured) } }
    }

    /**
     * After approval, supply one reviewed credential per included document, the same origin and the platform's
     * raw request and encryption information. The wallet checks them against the retained preview,
     * verifies any reader signatures and applies the configured trust policy before signing.
     * A changed request, credential or previously reviewed reader decision needs fresh consent.
     *
     * Once signing starts, even a failed attempt needs fresh consent. Success consumes the preview
     * before the host returns the HPKE-encrypted response to the platform. If delivery is uncertain,
     * check with the requester before starting a new request. Local success cannot confirm receipt.
     * Use [submitStatusReviewedAnnexCPresentation] when consent also depends on cached status.
     */
    public suspend fun submitAnnexCPresentation(
        submission: AnnexCSubmission,
    ): DigitalCredentialResponse {
        val captured = submission.copy(selectedCredentialOptions = submission.selectedCredentialOptions.toList())
        return withCredentialReads { annexCEngine.submit(captured) }
    }

    /**
     * Resolves an OpenID4VP request without sending a response. Show the verifier and the response
     * destination before offering to share or refuse. A continuation URL returned later is separate.
     * [PresentationPreviewResult.Invalid] means the wallet can prepare a protocol error for a
     * validated destination, including encryption when requested.
     * Validation errors that cannot be answered safely throw
     * [id.waltid.openid4vp.wallet.UnsafePresentationErrorResponseException], preserving the protocol
     * error and the separate response-safety failure. Resolution failures remain local exceptions.
     * Before returning, this can fetch a Request Object, resolve verifier identity and contact SD-JWT
     * type metadata hosts for stored candidates, even for an inline request. Check the
     * [verifier trust guide](https://docs.walt.id/community-stack/mobile-wallet/security#authenticate-a-remote-verifier)
     * before enabling preview. Retain the handle on this open wallet. After closing, obtain a fresh preview.
     */
    public suspend fun previewPresentation(requestUrl: String): PresentationPreviewResult = withCredentialReads {
        val result = WalletPresentationHandler.previewPresentationWithTrust(
            wallet = wallet,
            request = PreviewPresentationRequest(
                requestUrl = Url(requestUrl.trim()),
            ),
            transactionDataTypeRegistry = { request ->
                if (request.transactionData.isNullOrEmpty()) TransactionDataTypeRegistry()
                else transactionPresentation().transactionRegistry
            },
            clientIdTrustConfiguration = presentation.verifierTrust,
            onEvent = ::emitSessionEvent,
        )

        try {
            result.toPresentationPreviewResult(preferredLocales, loadedPresentation?.transactionDataProfiles.orEmpty())
        } catch (failure: Throwable) {
            // No handle reached the caller, so it cannot discard this request itself.
            withContext(NonCancellable) { WalletPresentationHandler.discardPreview(wallet, result.handle) }
            throw failure
        }
    }

    /**
     * Captures effective claims, any additional Self-Issued ID Token identity, status advisories
     * and every transaction with its authorizing credential. Review does not sign or send a response.
     * Show all of these details before approval.
     * Resolving a holder DID can contact its resolver.
     * Starting a new review for the preview supersedes its previous review.
     * @param previewHandle Ready preview created by this open wallet.
     * @param selection Credentials and disclosure choices from that preview. Omitted disclosures use request-matched defaults.
     * @param did Holder DID, or null to follow the configured holder DID policy.
     * @return The review to display and pass to [submitPresentation] after confirmation.
     */
    public suspend fun reviewPresentation(
        previewHandle: PresentationPreviewHandle,
        selection: PresentationSelection,
        did: String? = null,
    ): PresentationReview = withCredentialReads {
        PresentationReview(WalletPresentationHandler.retainPresentationReview(wallet,
            SubmitPresentationRequest(CorePresentationPreviewHandle(previewHandle.value), selection.coreCredentials(),
                selection.coreDisclosures(), did = did), paymentConsentPolicy), loadedPresentation?.transactionDataProfiles.orEmpty())
    }

    /**
     * Signs and submits the latest confirmed review from this wallet. A successful submission consumes the preview.
     * Each built-in payment requires fresh biometric signing with its selected credential key.
     * Obtain fresh approval if the review changes. If transmission is interrupted, check with the
     * verifier before resending because data may already have left the wallet.
     * @param review Wallet-issued review that the holder just confirmed.
     * @return A prepared response for host delivery or the outcome of transmitting it to the verifier.
     * @throws id.walt.wallet2.handlers.PresentationReviewChangedException if the retained review was superseded or its inputs changed.
     * @throws id.walt.wallet2.status.CredentialStatusReviewChangedException if a selected status advisory changed.
     */
    public suspend fun submitPresentation(review: PresentationReview): PresentationResult = withCredentialReads {
        WalletPresentationHandler.submitReviewedPresentation(wallet, review.retained,
            (loadedPresentation?.transactionRegistry ?: TransactionDataTypeRegistry()), scaAuthorizer, ::emitSessionEvent).toPresentationResult()
    }

    /** Dismisses the retained preview locally without sending a refusal. Use [rejectPresentation] to reply. */
    public suspend fun discardPresentationPreview(previewHandle: PresentationPreviewHandle): Unit = lifecycle.use {
        WalletPresentationHandler.discardPreview(
            wallet = wallet,
            handle = CorePresentationPreviewHandle(previewHandle.value),
        )
    }

    /**
     * Consumes the preview and answers the verifier. A direct post sends the refusal now. A redirect
     * returns a response for the app to deliver. Both can identify this interaction through state.
     * For `direct_post.jwt` the wallet encrypts the entire error or fails without a plaintext retry.
     * Use [discardPresentationPreview] when the holder wants to leave without replying.
     *
     * A ready request defaults to `access_denied`. Any [errorDescription] can reach the verifier,
     * so omit private details. For an invalid request the wallet fixes the code and omits the description.
     * Leave [errorCode] unset or pass the detected code. Delivery can fail after the preview is consumed.
     */
    public suspend fun rejectPresentation(
        previewHandle: PresentationPreviewHandle,
        errorCode: PresentationErrorCode? = null,
        errorDescription: String? = null,
    ): PresentationResult = withCredentialReads {
        WalletPresentationHandler.rejectPresentation(
            wallet = wallet,
            request = RejectPresentationRequest(
                previewHandle = CorePresentationPreviewHandle(previewHandle.value),
                errorCode = errorCode?.errorCode,
                errorDescription = errorDescription,
            ),
            onEvent = ::emitSessionEvent,
        ).toPresentationResult()
    }

    /**
     * Deletes the local data owned by this wallet.
     *
     * If registration is enabled, deletion also attempts to withdraw presentation entries.
     * For confirmed removal, call [withdrawDigitalCredentialRegistration] and check the result
     * before deleting. On iOS reconcile the saved projection with the platform.
     *
     * A running wallet or signing-identity operation rejects deletion with [WalletStorageInUseException] before changing anything.
     * Close other in-process wallets that share this storage before deletion. Hosts sharing storage with
     * another process must coordinate erasure across processes. A cancelled caller stops before
     * admission. Once admitted, cleanup survives cancellation. A closed handle can reopen the
     * current data at the original location. Retire old handles before reusing it.
     * Platform key/database removal cannot roll back. On failure, retry this method on the same
     * instance. Ordinary operations throw [WalletClosedException]. Successful deletion is idempotent.
     * Track pending deletion outside the wallet. After process exit reopen with the original stores
     * and resume teardown before normal use. Remote backup copies need separate cleanup.
     * See [Close or Erase a Wallet](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#close-or-erase-a-wallet).
     */
    public suspend fun deleteLocalData(): Unit = lifecycle.delete(admit = { persistenceOwner?.storageLease?.beginErase() }) {
        if (!localStoresCleared) {
            val owner = persistenceOwner
            if (persistenceClosed && owner != null) {
                val reopened = owner.openForDeletion()
                try {
                    reopened.clearLocalStores()
                } finally {
                    reopened.close()
                }
            } else {
                clearLocalStores()
            }
            // Reopening storage for erasure must respect withdrawal on the original handle.
            registration.afterDeletion()
            localStoresCleared = true
        }
        closePersistence()
        deleteLocalPersistence()
        persistenceOwner?.storageLease?.finishErase()
    }

    /**
     * Starts the authorization-code browser request for an accepted issuance session.
     *
     * State, PKCE, PAR, client attestation, and the callback continuation are created only by
     * this explicit acceptance transition.
     */
    internal suspend fun beginAuthorizationIssuance(
        sessionId: String,
        registration: IssuanceClientRegistration,
        credentials: List<IssuanceCredentialSelection>? = null,
    ): WalletIssuanceAuthorization = lifecycle.use {
        issuanceKeys.withSelections(credentials) { reviewed, prepare, accepted ->
            issuanceSessions.beginAuthorization(
                sessionId, ClientConfiguration(registration.clientId, listOf(registration.redirectUri)), prepare, accepted,
                dedicatedAuthorizationServer = registration.dedicatedAuthorizationServer,
                reviewedSelections = reviewed,
            )
        }
    }

    /** Continues a pre-authorized session after review and optional transaction-code collection. */
    internal suspend fun continuePreAuthorizedIssuance(
        sessionId: String,
        clientId: String?,
        transactionCode: String?,
        credentials: List<IssuanceCredentialSelection>?,
    ): WalletIssuanceOutcome = lifecycle.use {
        issuanceKeys.withSelections(credentials) { reviewed, prepare, accepted ->
            issuanceSessions.continuePreAuthorized(
                sessionId = sessionId,
                transactionCode = transactionCode?.ifBlank { null },
                clientId = clientId,
                reviewedSelections = reviewed,
                prepareCredentials = prepare,
                onCredentialsAccepted = accepted,
            )
        }.alsoRefreshDigitalCredentialRegistration()
    }

    /** Returns the local review state. If unavailable, check the original exchange and saved credentials before starting another offer. */
    public suspend fun issuanceReviewState(sessionId: IssuanceSessionId): WalletIssuanceReviewState =
        lifecycle.use { localSessions.reviewState(sessionId.value) }

    private suspend fun stopWalletWork() {
        migrationStore?.close()
        WalletPresentationHandler.clearPreviews(wallet)
        proximityCoordinator.shutdown()
        wallet.awaitCredentialStatusServiceClose()
        disclosureReader?.close()
        if (issuanceService.isInitialized()) localSessions.close()
    }

    private val migration: WalletMigration get() = checkNotNull(migrationStore) { "Migration requires a wallet opened with Wallet.open" }

    /** Writes a TS10 compact JWE to the borrowed sink. The host closes and publishes the document. */
    internal suspend fun exportMigration(review: MigrationExportReview, includeValuesFor: Set<String>, passphrase: CharArray,
        destination: Sink, includeHistory: Boolean): Unit = lifecycle.use { retainedHistory.integrityChecked { migration.export(review, includeValuesFor, passphrase, destination, includeHistory) } }

    internal suspend fun discardMigrationReview(token: String) { migration.discard(token) }

    internal suspend fun restoreMigration(review: MigrationImportReview, itemIds: Set<String>, restoreHistory: Boolean): MigrationRestore =
        lifecycle.use { migration.apply(this, review, itemIds, restoreHistory) }

    /** Marks the selected restore item before the host opens its trusted service in a browser. */
    internal suspend fun beginMigrationIssuerVisit(restoreId: String, itemId: String): String =
        lifecycle.use { migration.beginVisit(restoreId, itemId) }

    /** Reviews an actual offer obtained during a selected issuer visit. */
    internal suspend fun submitMigrationOffer(restoreId: String, itemId: String, offer: IssuanceRequest): IssuanceSession =
        lifecycle.use { migration.submitOffer(this, restoreId, itemId, offer) }

    internal suspend fun postponeMigrationItem(id: String, item: String) = lifecycle.use { migration.postpone(id, item) }

    internal suspend fun nextMigrationReissuance(id: String): MigrationReissuanceStep = lifecycle.use { migration.next(this, id) }
    internal suspend fun migrationIssuanceStep(sessionId: String): MigrationReissuanceStep? {
        val state = issuanceSessions.offerState(sessionId)
        if (state is IssuanceOfferState.AwaitingConsent)
            return MigrationReissuanceStep.ReviewOffer(IssuanceSession.from(state.review, this))
        val deferred = issuanceSessions.listIssuanceContinuations().firstOrNull { it.retention?.sessionId == sessionId }
        return when {
            deferred != null -> MigrationReissuanceStep.ResumeDeferred(DeferredIssuanceId(deferred.id))
            state == IssuanceOfferState.InProgress -> MigrationReissuanceStep.AwaitingIssuance(IssuanceSessionId(sessionId))
            else -> null
        }
    }

    internal suspend fun recoverMigration() {
        if (migrationStore?.recover() == true) notifyCredentialInventoryChanged()
    }

    internal suspend fun notifyCredentialInventoryChanged() {
        wallet.notifyCredentialStatusInventoryChanged()
        registration.afterMutation()
    }

    private fun closePersistence() {
        if (persistenceClosed) return
        persistenceOwner?.close?.invoke()
        if (providers.isInitialized()) issuanceProviders.close()
        persistenceClosed = true
    }

    private suspend fun clearLocalStores() {
        migrationStore?.forgetPendingWork()
        statusMaintenance?.retire()
        stopWalletWork()
        try {
            localSessions.closeSessions()
        } finally {
            localSessions.close()
        }
        signingIdentityManager?.removePendingKeyForErase()
        keyStore.listKeys().toList().forEach { key -> keyStore.removeKey(key.keyId) }
        credentialStore.orderedIds().forEach { credentialStore.removeCredential(it) }
        didStore.didsForErasure().forEach { didStore.removeDid(it) }
    }

    private var persistenceClosed = false
    private val lifecycle = WalletLifecycle()
    private val disclosureReader = walletDisclosureReader()

    private suspend inline fun <T> withCredentialReads(crossinline block: suspend () -> T): T = lifecycle.use {
        if (disclosureReader == null) block() else withContext(disclosureReader) { block() }
    }

    private var localStoresCleared = false

    private val paymentConsentResolver = PaymentConsentResolver(presentation.paymentCredentialIssuers, paymentMetadataHttpClient)

    private val paymentConsentPolicy get() = PaymentConsentPolicy(
        paymentConsentResolver, preferredLocales,
        mdocPaymentSigner = scaAuthorizer?.takeIf { loadedPresentation?.transactionDataProfiles.orEmpty().any { it.allowMdoc } }?.let { it::mdocPaymentSigner },
    )

    private val eventStream = walletEventStream()

    // Successful selection (including opt-out) belongs to this handle. A thrown lookup remains retryable.
    private val providers = lazy {
        IssuanceProviders(walletProvider?.invoke(), keyAttestation, attestationConfig, attestationProvider, issuanceHttpClient)
    }
    private val issuanceProviders by providers

    private val issuanceSessionState = WalletIssuanceSessionState(walletId, issuanceSessionStore, retainResults = true)

    private val wallet = CoreWallet(
        id = walletId,
        keyStores = listOf(keyStore),
        didStore = didStore,
        holderDidPolicy = HolderDidPolicy.OptIn(automaticHolderDid),
        credentialStores = listOf(credentialStore),
        history = migrationStore?.log,
    ).isolatePresentationPreviews().attachReceiptTrust(receiptTrust).attachIssuanceSessionState(issuanceSessionState).also { created ->
        migrationStore?.let { created.attachIssuanceDelivery(it::delivery) }
        if (managedCredentialStatus) created.configureCredentialStatusService {
            WalletCredentialStatusService.managed(it, disclosureReader ?: EmptyCoroutineContext, ::managedCredentialStatusTrustPolicy)
        }
    }

    private val registration = CredentialRegistration(wallet, credentialRegistry, preferredLocales, registrationProjection, onDigitalCredentialRegistryChanged)

    private val annexCEngine = AnnexCPresentationEngine(
        wallet = wallet,
        readerPolicy = annexCReaderPolicy,
        selectedRegistryCredentials = wallet::selectedRegistryCredentials,
    )

    private val proximityCoordinator = ProximityCoordinator(
        wallet = wallet,
        bleTransportFactory = proximityTransportFactory,
        nfcHostPlatformAdapter = proximityNfcHostPlatformAdapter,
        wifiAwareTransportFactory = proximityWifiAwareTransportFactory,
    )

    private val signingIdentityManager = createSigningIdentityManager?.invoke(lifecycle, registration::afterMutation)
    private val issuanceKeys = IssuanceKeys(
        keyStore, didStore, signingIdentityManager, defaultKeyUseAuthorizationPolicy, generateAndPersistHolderKey,
    )

    // Use one engine for local recovery and remote exchanges. Only the latter need a provider decision.
    private val issuanceService = lazy {
        WalletIssuanceSessionService(
            wallet = wallet,
            clientAttestation = { issuanceProviders.attestationAssembler },
            metadataTrustResolver = credentialIssuerMetadataTrustResolver,
            onEvent = ::emitSessionEvent,
            runtimeState = issuanceSessionState,
            httpClient = issuanceHttpClient,
            checkKeyPolicy = issuanceKeys::checkPolicy,
            developmentHttpOrigins = developmentHttpOrigins,
            canDelegateKeyAttestation = { issuanceProviders.canDelegateKeys },
            canSignNotification = { keyStore.keyUseAuthorizationPolicy(it) == KeyUseAuthorizationPolicy.None },
        )
    }
    private val localSessions by issuanceService
    private val issuanceSessions by lazy {
        issuanceProviders.configure(wallet)
        localSessions
    }

    private val statusUpdates: Flow<WalletCredentialStatusSnapshot> = flow {
        val service = lifecycle.use { wallet.credentialStatuses() }
        emitAll(service.observe())
    }

    /**
     * Re-registers platform credential metadata whenever a transition actually stored a credential.
     *
     * [WalletIssuanceOutcome.Deferred] and [WalletIssuanceOutcome.Failed] are both included because
     * either can report credentials that were already stored before the session stopped advancing.
     *
     * The outcome is returned unchanged: a credential that was stored has been issued, so a platform
     * registry that could not be updated afterwards must not present itself as an issuance failure.
     */
    private suspend fun WalletIssuanceOutcome.alsoRefreshDigitalCredentialRegistration(): WalletIssuanceOutcome =
        also {
            val storedCredentialIds = when (it) {
                is WalletIssuanceOutcome.Stored -> it.credentialIds
                is WalletIssuanceOutcome.Deferred -> it.storedCredentialIds
                is WalletIssuanceOutcome.Failed -> it.storedCredentialIds
                is WalletIssuanceOutcome.Cancelled -> emptyList()
            }
            if (storedCredentialIds.isNotEmpty()) registration.afterMutation()
        }

    private suspend fun emitSessionEvent(event: WalletSessionEvent) {
        event.toWalletEvent()?.let(eventStream::tryEmit)
    }

}

internal suspend fun WalletDidStore.didsForErasure(): List<String> =
    if (this is WalletDidIndex) listDidStrings() else listDids().map { it.did }.toList()

/** Share actions the host can observe. The wallet cannot infer delivery to a recipient. */
public enum class ReportHandoff {
    /** The holder initiated system sharing. This does not confirm delivery. */
    Started,
    /** The holder stopped before sharing or cancelled the share sheet. */
    Cancelled,
}
