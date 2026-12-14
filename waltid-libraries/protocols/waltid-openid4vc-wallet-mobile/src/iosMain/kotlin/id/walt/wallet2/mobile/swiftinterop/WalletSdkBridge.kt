package id.walt.wallet2.mobile.swiftinterop

import id.walt.wallet2.mobile.MobileWallet
import id.walt.wallet2.mobile.CredentialStatusMaintenanceEnrollment
import id.walt.wallet2.mobile.CredentialStatusMaintenancePreference
import id.walt.wallet2.mobile.identity.*
import id.walt.wallet2.mobile.MobileWalletAnnexCPreview
import id.walt.wallet2.mobile.MobileWalletAnnexCRequest
import id.walt.wallet2.mobile.MobileWalletAnnexCSubmission
import id.walt.wallet2.mobile.MobileWalletCredential
import id.walt.wallet2.data.WalletCredentialSummary
import id.walt.wallet2.mobile.MobileWalletCredentialRead
import id.walt.wallet2.status.WalletCredentialStatusSnapshot
import id.walt.wallet2.status.CredentialStatusRefreshResult
import id.walt.wallet2.status.CredentialStatusRefreshMode
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.catch
import kotlinx.serialization.builtins.ListSerializer
import id.walt.wallet2.mobile.MobileWalletEvent
import id.walt.wallet2.mobile.MobileWalletKeyType
import id.walt.wallet2.mobile.MobileWalletIssuanceRequest
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.wallet2.mobile.MobileWalletCredentialSelection
import id.walt.wallet2.mobile.MobileWalletHolderBinding
import id.walt.wallet2.mobile.MobileWalletPresentationCredentialSelection
import id.walt.wallet2.mobile.MobileWalletPresentationDisclosureSelection
import id.walt.wallet2.mobile.MobileWalletPresentationErrorCode
import id.walt.wallet2.mobile.MobileWalletPresentationPreviewResult
import id.walt.wallet2.mobile.MobileWalletPreparedPresentationReview
import id.walt.wallet2.mobile.MobileWalletPresentationPreviewHandle
import id.walt.wallet2.mobile.MobileWalletPresentationResult
import id.walt.wallet2.mobile.ProximityCapabilities
import id.walt.wallet2.mobile.ProximityConfiguration
import id.walt.wallet2.mobile.ProximitySession
import id.walt.wallet2.mobile.MobileWalletDigitalCredentialCapabilities
import id.walt.wallet2.mobile.MobileWalletDigitalCredentialResponse
import id.walt.wallet2.handlers.WalletIssuanceReviewState
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceContinuation
import id.walt.wallet2.handlers.WalletIssuanceAuthorization
import id.walt.wallet2.handlers.WalletIssuanceBatchSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

internal suspend fun <T> walletBridgeCall(block: suspend () -> T): WalletBridgeResult<T> =
    try {
        WalletBridgeResult.Success(block())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        WalletBridgeResult.Failure(WalletBridgeError.fromThrowable(throwable))
    }

/**
 * iOS-facing bridge around [MobileWallet] operations.
 *
 * The bridge keeps errors and results explicit for Swift callers while preserving the small
 * cross-platform wallet API shape.
 */
public class WalletSdkBridge private constructor(
    private val operations: WalletSdkBridgeOperations,
    private val eventFlow: Flow<MobileWalletEvent>,
) {
    /**
     * Creates a bridge backed by the supplied [MobileWallet].
     */
    public constructor(wallet: MobileWallet) : this(
        operations = MobileWalletSdkBridgeOperations(wallet),
        eventFlow = wallet.events,
    )

    /**
     * Buffered stream of recent issuance and presentation events emitted by the bridged wallet.
     */
    public val events: Flow<MobileWalletEvent> = eventFlow

    /** Initial/current status values, including freshness changes, with bounded native delivery. */
    public val credentialStatuses: Flow<WalletBridgeCredentialStatusUpdate>
        get() = operations.credentialStatuses.map<WalletCredentialStatusSnapshot, WalletBridgeCredentialStatusUpdate> {
            WalletBridgeCredentialStatusUpdate.Snapshot(it.toStatusBridgeSnapshot())
        }.catch { cause ->
            if (cause is CancellationException) throw cause
            emit(WalletBridgeCredentialStatusUpdate.Failure(WalletBridgeError.fromThrowable(
                IllegalStateException("Credential status observation failed"))))
        }

    /** Local composed reads; no status endpoint is requested. */
    public suspend fun credentialReads(): WalletBridgeResult<List<WalletBridgeCredentialRead>> = walletBridgeCall {
        operations.credentialReads().map { it.toStatusBridgeRead() }
    }

    /** Card inventory for Swift, including the small format-specific type hints. */
    public suspend fun credentialSummaries(): WalletBridgeResult<List<WalletBridgeCredentialSummary>> = walletBridgeCall {
        operations.credentialSummaries().map(::WalletBridgeCredentialSummary)
    }

    /** Reads one full credential when present. */
    public suspend fun credentialRead(credentialId: String): WalletBridgeResult<WalletBridgeCredentialRead?> = walletBridgeCall {
        operations.credentialRead(credentialId)?.toStatusBridgeRead()
    }

    /** Reads the current opt-in on the foreground wallet. */
    public suspend fun credentialStatusMaintenanceEnrollment(): WalletBridgeResult<WalletBridgeStatusMaintenanceEnrollment> =
        walletBridgeCall { operations.credentialStatusMaintenanceEnrollment().toMaintenanceBridgeEnrollment() }

    /** Changes the managed foreground wallet's maintenance authorization. */
    public suspend fun setCredentialStatusMaintenance(preference: String): WalletBridgeResult<WalletBridgeStatusMaintenanceEnrollment> =
        walletBridgeCall {
            operations.setCredentialStatusMaintenance(CredentialStatusMaintenancePreference.valueOf(preference)).toMaintenanceBridgeEnrollment()
        }

    /** Announces another handle's committed local status. */
    public suspend fun invalidateCredentialStatusSnapshot(): WalletBridgeResult<Unit> =
        walletBridgeCall { operations.invalidateCredentialStatusSnapshot() }

    /** Reconciles the automatic-check preference with this wallet's current background grant. */
    public suspend fun reconcileCredentialStatusMaintenance(
        automaticChecks: Boolean, resumePaused: Boolean,
    ): WalletBridgeResult<WalletBridgeStatusMaintenanceEnrollment> = walletBridgeCall {
        operations.reconcileCredentialStatusMaintenance(automaticChecks, resumePaused).toMaintenanceBridgeEnrollment()
    }

    /** Acknowledges the exact notice that was displayed. */
    public suspend fun acknowledgeCredentialStatusNotice(credentialId: String, version: String): WalletBridgeResult<Unit> =
        walletBridgeCall { operations.acknowledgeCredentialStatusNotice(credentialId, version) }

    /** Explicit wallet-scoped status check, preserving typed partial outcomes. */
    public suspend fun refreshCredentialStatuses(credentialIds: List<String>? = null, force: Boolean = false): WalletBridgeResult<String> = walletBridgeCall {
        credentialStatusJson.encodeToString(ListSerializer(CredentialStatusRefreshResult.serializer()),
            operations.refreshCredentialStatuses(credentialIds, if (force) CredentialStatusRefreshMode.FORCE else CredentialStatusRefreshMode.IF_DUE))
    }

    /** Local status snapshot, independent of artwork/credential JSON normalization. */
    public suspend fun credentialStatusSnapshot(): WalletBridgeResult<String> = walletBridgeCall {
        operations.credentialStatusSnapshot().toStatusBridgeSnapshot()
    }

    /** Closes this instance and status observers without deleting persisted data. */
    public suspend fun close(): WalletBridgeResult<Unit> = walletBridgeCall { operations.close() }

    /** Attaches runtime key attestation support to this wallet instance. */
    public suspend fun attachKeyAttestationProvider(
        provider: WalletBridgeKeyAttestationProvider,
    ): WalletBridgeResult<Unit> = walletBridgeCall { operations.attachKeyAttestationProvider(provider) }

    /** Attaches issuer-specific runtime key attestation support to this wallet instance. */
    public suspend fun attachKeyAttestationProviderResolver(
        resolver: WalletBridgeKeyAttestationProviderResolver,
    ): WalletBridgeResult<Unit> = walletBridgeCall { operations.attachKeyAttestationProviderResolver(resolver) }

    /** Reopens the selected identity or creates the configured default through the shared lifecycle. */
    public suspend fun initializeSigningIdentity(): WalletBridgeResult<SigningIdentityOperationResult> =
        walletBridgeCall { operations.signingIdentity.initialize() }

    /** Reports current provider prerequisites, including unavailable integrations. */
    public suspend fun signingIdentityRecoveryProviderStatuses(): WalletBridgeResult<List<IdentityRecoveryProviderStatus>> =
        walletBridgeCall { operations.signingIdentity.recoveryProviderStatuses() }

    /** Enumerates complete SDK-owned identity choices. */
    public suspend fun signingIdentityCreationOptions(intent: SigningIdentityIntent = SigningIdentityIntent.WithoutRecovery,
        attestation: SigningIdentityAttestationRequest = SigningIdentityAttestationRequest.None): WalletBridgeResult<SigningIdentityCreationOptions> =
        walletBridgeCall { operations.signingIdentity.creationOptions(intent, attestation) }

    /** Creates the identity described by an SDK-issued option. */
    public suspend fun createSigningIdentity(option: SigningIdentityCreationOption): WalletBridgeResult<SigningIdentityOperationResult> =
        walletBridgeCall { operations.signingIdentity.create(option) }

    /** Reads the active, pending or unavailable identity state. */
    public suspend fun signingIdentityState(): WalletBridgeResult<SigningIdentityState> =
        walletBridgeCall { operations.signingIdentity.state() }

    /** Requests deletion without claiming that every synchronized copy has disappeared. */
    public suspend fun deleteSigningIdentityRecovery(candidate: SigningIdentityRecoveryCandidate): WalletBridgeResult<RecoveryReceipt> =
        walletBridgeCall { operations.signingIdentity.deleteRecovery(candidate) }

    /** Resumes an interrupted identity operation. */
    public suspend fun resumeSigningIdentity(identityId: String): WalletBridgeResult<SigningIdentityOperationResult> =
        walletBridgeCall { operations.signingIdentity.resumePending(identityId) }

    /** Cancels pending local setup without deleting an already submitted provider record. */
    public suspend fun cancelPendingSigningIdentity(identityId: String): WalletBridgeResult<Unit> =
        walletBridgeCall { operations.signingIdentity.cancelPending(identityId) }

    /** Offers backup only for an existing exportable key or retained recovery secret. */
    public suspend fun signingIdentityBackupOptions(identityId: String): WalletBridgeResult<List<SigningIdentityBackupOption>> =
        walletBridgeCall { operations.signingIdentity.backupOptions(identityId) }

    /** Submits a selected identity backup. */
    public suspend fun backupSigningIdentity(option: SigningIdentityBackupOption): WalletBridgeResult<SigningIdentityOperationResult> =
        walletBridgeCall { operations.signingIdentity.backup(option) }

    /** Lists explicitly configured private-key custodians under the current export policy. */
    public suspend fun signingIdentityCustodyOptions(identityId: String): WalletBridgeResult<List<SigningIdentityCustodyOption>> =
        walletBridgeCall { operations.signingIdentity.custodyOptions(identityId) }

    /** Imports a copy into an explicit custodian without claiming portable recovery. */
    public suspend fun copySigningIdentityToCustody(option: SigningIdentityCustodyOption): WalletBridgeResult<SigningIdentityCustodyResult> =
        walletBridgeCall { operations.signingIdentity.copyToCustody(option) }

    /** Discovers safe backup references from registered providers. */
    public suspend fun signingIdentityRecoveryDiscovery(): WalletBridgeResult<SigningIdentityRecoveryDiscovery> =
        walletBridgeCall { operations.signingIdentity.discoverRecovery() }

    /** Validates a backup and offers supported restoration destinations. */
    public suspend fun signingIdentityRestorationOptions(candidate: SigningIdentityRecoveryCandidate): WalletBridgeResult<List<SigningIdentityRestorationOption>> =
        walletBridgeCall { operations.signingIdentity.restorationOptions(candidate) }

    /** Restores the exact original signing identity. */
    public suspend fun restoreSigningIdentity(option: SigningIdentityRestorationOption): WalletBridgeResult<SigningIdentityOperationResult> =
        walletBridgeCall { operations.signingIdentity.restore(option) }

    /** Explicitly creates platform holder keys for a batch. Never called implicitly by issuance. */
    public suspend fun createIssuanceHolderKeys(
        count: Int,
        keyType: MobileWalletKeyType? = null,
        didMethod: String? = null,
        keyUseAuthorizationPolicy: WalletBridgeKeyUseAuthorizationPolicy? = null,
    ): WalletBridgeResult<List<MobileWalletHolderBinding>> = walletBridgeCall {
        operations.createIssuanceHolderKeys(count, keyType, didMethod, keyUseAuthorizationPolicy?.toCorePolicy())
    }

    /** Checks whether a key-use authorization request is supported without creating a key. */
    public suspend fun keyUseAuthorizationPreflight(
        keyType: MobileWalletKeyType = MobileWalletKeyType.secp256r1,
        policy: WalletBridgeKeyUseAuthorizationPolicy = WalletBridgeKeyUseAuthorizationPolicy.BiometricCurrentSet,
    ): WalletBridgeResult<WalletBridgeKeyPreflight> =
        walletBridgeCall { operations.keyUseAuthorizationPreflight(keyType, policy.toCorePolicy()).toBridgeModel() }

    /** Resolves an offer and starts its bound OpenID4VCI issuance session. */
    public suspend fun startIssuance(
        request: MobileWalletIssuanceRequest,
    ): WalletBridgeResult<WalletIssuanceBatchSession> =
        walletBridgeCall { operations.startIssuance(request) }

    /** Local state of the issuance review. */
    public suspend fun issuanceReviewState(sessionId: String): WalletBridgeResult<WalletIssuanceReviewState> =
        walletBridgeCall { operations.issuanceReviewState(sessionId) }

    /** Starts the authorization-code browser request for an accepted issuance session. */
    public suspend fun beginAuthorizationIssuance(
        sessionId: String,
        credentials: List<MobileWalletCredentialSelection>? = null,
    ): WalletBridgeResult<WalletIssuanceAuthorization> =
        walletBridgeCall { operations.beginAuthorizationIssuance(sessionId, credentials) }

    /** Continues one reviewed pre-authorized issuance session. */
    public suspend fun continuePreAuthorizedIssuance(
        sessionId: String,
        transactionCode: String? = null,
        credentials: List<MobileWalletCredentialSelection>? = null,
    ): WalletBridgeResult<WalletIssuanceOutcome> =
        walletBridgeCall { operations.continuePreAuthorizedIssuance(sessionId, transactionCode, credentials) }

    /** Continues one authorization-code issuance session after its browser callback. */
    public suspend fun continueAuthorizationIssuance(
        sessionId: String,
        callbackUri: String,
    ): WalletBridgeResult<WalletIssuanceOutcome> =
        walletBridgeCall { operations.continueAuthorizationIssuance(sessionId, callbackUri) }

    /** Continues the accepted issuance after a fresh holder decision. */
    public suspend fun retryIssuanceSigning(sessionId: String): WalletBridgeResult<WalletIssuanceOutcome> =
        walletBridgeCall { operations.retryIssuanceSigning(sessionId) }

    /** Declines signing for the original issuance session and preserves earlier deliveries. */
    public suspend fun declineIssuanceSigning(sessionId: String): WalletBridgeResult<WalletIssuanceOutcome> =
        walletBridgeCall { operations.declineIssuanceSigning(sessionId) }

    /** Cancels one active issuance session and discards its continuation material. */
    public suspend fun cancelIssuance(
        sessionId: String,
    ): WalletBridgeResult<WalletIssuanceOutcome> =
        walletBridgeCall { operations.cancelIssuance(sessionId) }

    /** Lists retained deferred handles without polling or exposing protocol secrets. */
    public suspend fun listDeferredIssuance(): WalletBridgeResult<List<WalletIssuanceContinuation>> =
        walletBridgeCall { operations.listDeferredIssuance() }

    /**
     * Reports OpenID4VCI `credential_deleted` for a credential the holder rejected instead of storing.
     */
    public suspend fun rejectIssuedCredential(
        notificationId: String,
        accessToken: String,
        credentialIssuerBaseUrl: String? = null,
        notificationEndpoint: String? = null,
        eventDescription: String? = null,
    ): WalletBridgeResult<Unit> =
        walletBridgeCall {
            operations.rejectIssuedCredential(
                notificationId = notificationId,
                accessToken = accessToken,
                credentialIssuerBaseUrl = credentialIssuerBaseUrl,
                notificationEndpoint = notificationEndpoint,
                eventDescription = eventDescription,
            )
        }

    /** Resumes one deferred credential issuance result. */
    public suspend fun resumeDeferredIssuance(
        deferredCredentialId: String,
    ): WalletBridgeResult<WalletIssuanceOutcome> =
        walletBridgeCall { operations.resumeDeferredIssuance(deferredCredentialId) }

    /**
     * Lists credential summaries stored in the bridged wallet.
     */
    public suspend fun credentials(): WalletBridgeResult<List<MobileWalletCredential>> =
        walletBridgeCall {
            operations.credentials()
        }

    /**
     * Removes one stored credential by wallet-local identifier.
     */
    public suspend fun deleteCredential(credentialId: String): WalletBridgeResult<Boolean> =
        walletBridgeCall {
            operations.deleteCredential(credentialId)
        }

    /**
     * Deletes wallet-local state and managed persistence material.
     */
    public suspend fun deleteWallet(): WalletBridgeResult<Unit> =
        walletBridgeCall {
            operations.deleteWallet()
        }

    /**
     * Presents matching wallet credentials to an OpenID4VP verifier request.
     */
    public suspend fun present(
        requestUrl: String,
        did: String? = null,
        runPolicies: Boolean? = null,
    ): WalletBridgeResult<MobileWalletPresentationResult> =
        walletBridgeCall {
            operations.present(
                requestUrl = requestUrl,
                did = did,
                runPolicies = runPolicies,
            )
        }

    /**
     * Resolves and previews an OpenID4VP presentation request without submitting credentials.
     */
    public suspend fun previewPresentation(
        requestUrl: String,
    ): WalletBridgeResult<MobileWalletPresentationPreviewResult> =
        walletBridgeCall {
            operations.previewPresentation(requestUrl = requestUrl)
        }

    /** Projects option data to type hints for hosts using authoritative claim review. */
    public suspend fun previewPresentationForClaimReview(requestUrl: String): WalletBridgeResult<MobileWalletPresentationPreviewResult> =
        walletBridgeCall { operations.previewPresentationForClaimReview(requestUrl) }

    /** Prepares exact selection data through the same typed error/cancellation bridge as submission. */
    public suspend fun reviewPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        did: String? = null,
    ): WalletBridgeResult<MobileWalletPreparedPresentationReview> = walletBridgeCall {
        operations.reviewPresentation(previewHandle, selectedCredentialOptions, selectedDisclosureOptions, did)
    }

    /** Resolves authenticated payment instructions without signing. */
    public suspend fun preparePaymentConsent(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        did: String? = null,
    ): WalletBridgeResult<WalletBridgePaymentConsentPreparation> = walletBridgeCall {
        WalletBridgePaymentConsentPreparation(operations.preparePaymentConsent(previewHandle, selectedCredentialOptions, selectedDisclosureOptions, did))
    }

    /** Submits the selected credentials, acknowledging the prepared payment revision when required. */
    public suspend fun submitStatusReviewedPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>?,
        reviewedStatus: Map<String, String>, did: String?, runPolicies: Boolean?, paymentConsentRevision: String?,
    ): WalletBridgeResult<MobileWalletPresentationResult> = walletBridgeCall {
        operations.submitStatusReviewedPresentation(previewHandle, selectedCredentialOptions, selectedDisclosureOptions, reviewedStatus, did, runPolicies, paymentConsentRevision)
    }

    /** Submits an ordinary presentation using the existing confirmation behavior. */
    public suspend fun submitPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>? = null,
        did: String? = null,
        runPolicies: Boolean? = null,
        paymentConsentRevision: String? = null,
    ): WalletBridgeResult<MobileWalletPresentationResult> =
        walletBridgeCall {
            operations.submitPresentation(
                previewHandle = previewHandle,
                selectedCredentialOptions = selectedCredentialOptions,
                selectedDisclosureOptions = selectedDisclosureOptions,
                did = did,
                runPolicies = runPolicies,
                paymentConsentRevision = paymentConsentRevision,
            )
        }

    /** Rejects one reviewed presentation and consumes its preview. */
    public suspend fun rejectPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        errorCode: MobileWalletPresentationErrorCode? = null,
        errorDescription: String? = null,
    ): WalletBridgeResult<MobileWalletPresentationResult> =
        walletBridgeCall {
            operations.rejectPresentation(
                previewHandle = previewHandle,
                errorCode = errorCode,
                errorDescription = errorDescription,
            )
        }

    /** Discards one reviewed presentation locally. */
    public suspend fun discardPresentationPreview(
        previewHandle: MobileWalletPresentationPreviewHandle,
    ): WalletBridgeResult<Unit> =
        walletBridgeCall { operations.discardPresentationPreview(previewHandle) }

    /** Checks proximity prerequisites without creating session material or preparing a radio. */
    public suspend fun proximityPresentationCapabilities(
        configuration: ProximityConfiguration,
    ): WalletBridgeResult<ProximityCapabilities> =
        walletBridgeCall { operations.proximityPresentationCapabilities(configuration) }

    /** Starts one single-use proximity presentation session. */
    public suspend fun startProximityPresentation(
        configuration: ProximityConfiguration,
    ): WalletBridgeResult<ProximitySession> =
        walletBridgeCall { operations.startProximityPresentation(configuration) }

    /** Returns the current iOS IdentityDocumentServices capability snapshot. */
    public fun digitalCredentialCapabilities(): MobileWalletDigitalCredentialCapabilities =
        operations.digitalCredentialCapabilities()

    /** Retains a parsed Annex C request for explicit native consent. */
    public suspend fun previewAnnexCPresentation(
        request: MobileWalletAnnexCRequest,
    ): WalletBridgeResult<MobileWalletAnnexCPreview> =
        walletBridgeCall { operations.previewAnnexCPresentation(request) }

    /** Verifies the post-consent raw request and builds the encrypted Annex C response. */
    public suspend fun submitStatusReviewedAnnexCPresentation(
        submission: MobileWalletAnnexCSubmission, reviewedStatus: Map<String, String>,
    ): WalletBridgeResult<MobileWalletDigitalCredentialResponse> = walletBridgeCall { operations.submitStatusReviewedAnnexCPresentation(submission, reviewedStatus) }

    /** Submits an approved Annex C response using the existing platform trust checks. */
    public suspend fun submitAnnexCPresentation(
        submission: MobileWalletAnnexCSubmission,
    ): WalletBridgeResult<MobileWalletDigitalCredentialResponse> =
        walletBridgeCall { operations.submitAnnexCPresentation(submission) }

    internal companion object {
        internal fun forOperations(
            operations: WalletSdkBridgeOperations,
            eventFlow: Flow<MobileWalletEvent> = emptyFlow(),
        ) = WalletSdkBridge(
            operations = operations,
            eventFlow = eventFlow,
        )
    }
}

internal interface WalletSdkBridgeOperations {
    suspend fun credentialStatusMaintenanceEnrollment(): CredentialStatusMaintenanceEnrollment? = null
    suspend fun setCredentialStatusMaintenance(preference: CredentialStatusMaintenancePreference): CredentialStatusMaintenanceEnrollment? = null
    suspend fun reconcileCredentialStatusMaintenance(
        automaticChecks: Boolean, resumePaused: Boolean,
    ): CredentialStatusMaintenanceEnrollment? = null

    suspend fun invalidateCredentialStatusSnapshot() {}
    suspend fun acknowledgeCredentialStatusNotice(credentialId: String, version: String) {}

    suspend fun attachKeyAttestationProviderResolver(resolver: WalletBridgeKeyAttestationProviderResolver): Unit =
        error("Key attestation resolution is not implemented by this test bridge")

    suspend fun attachKeyAttestationProvider(provider: WalletBridgeKeyAttestationProvider): Unit =
        error("Key attestation is not implemented by this test bridge")

    suspend fun proximityPresentationCapabilities(
        configuration: ProximityConfiguration,
    ): ProximityCapabilities = error("Proximity presentation is not implemented by this test bridge")

    suspend fun startProximityPresentation(
        configuration: ProximityConfiguration,
    ): ProximitySession = error("Proximity presentation is not implemented by this test bridge")

    val signingIdentity: SigningIdentityManager get() = error("Identity lifecycle is not supplied by this test double")
    fun digitalCredentialCapabilities(): MobileWalletDigitalCredentialCapabilities =
        error("Digital Credentials are not implemented by this test bridge")

    suspend fun previewAnnexCPresentation(request: MobileWalletAnnexCRequest): MobileWalletAnnexCPreview =
        error("Annex C is not implemented by this test bridge")

    suspend fun submitStatusReviewedAnnexCPresentation(submission: MobileWalletAnnexCSubmission, reviewedStatus: Map<String, String>): MobileWalletDigitalCredentialResponse = error("Annex C status review is unavailable")

    suspend fun submitAnnexCPresentation(
        submission: MobileWalletAnnexCSubmission,
    ): MobileWalletDigitalCredentialResponse = error("Annex C is not implemented by this test bridge")

    suspend fun keyUseAuthorizationPreflight(
        keyType: MobileWalletKeyType,
        policy: KeyUseAuthorizationPolicy,
    ): KeyUseAuthorizationSupport

    suspend fun createIssuanceHolderKeys(
        count: Int, keyType: MobileWalletKeyType?, didMethod: String?, policy: KeyUseAuthorizationPolicy?,
    ): List<MobileWalletHolderBinding>

    suspend fun startIssuance(request: MobileWalletIssuanceRequest): WalletIssuanceBatchSession

    suspend fun issuanceReviewState(sessionId: String): WalletIssuanceReviewState
    suspend fun beginAuthorizationIssuance(sessionId: String, credentials: List<MobileWalletCredentialSelection>?): WalletIssuanceAuthorization

    suspend fun continuePreAuthorizedIssuance(
        sessionId: String,
        transactionCode: String?,
        credentials: List<MobileWalletCredentialSelection>?,
    ): WalletIssuanceOutcome

    suspend fun continueAuthorizationIssuance(
        sessionId: String,
        callbackUri: String,
    ): WalletIssuanceOutcome

    suspend fun retryIssuanceSigning(sessionId: String): WalletIssuanceOutcome
    suspend fun declineIssuanceSigning(sessionId: String): WalletIssuanceOutcome

    suspend fun cancelIssuance(sessionId: String): WalletIssuanceOutcome

    suspend fun listDeferredIssuance(): List<WalletIssuanceContinuation>

    suspend fun rejectIssuedCredential(
        notificationId: String,
        accessToken: String,
        credentialIssuerBaseUrl: String?,
        notificationEndpoint: String?,
        eventDescription: String?,
    )

    suspend fun resumeDeferredIssuance(deferredCredentialId: String): WalletIssuanceOutcome

    suspend fun credentials(): List<MobileWalletCredential>
    suspend fun credentialSummaries(): List<WalletCredentialSummary>
    suspend fun credentialRead(credentialId: String): MobileWalletCredentialRead?
    suspend fun credentialReads(): List<MobileWalletCredentialRead>
    val credentialStatuses: Flow<WalletCredentialStatusSnapshot>
    suspend fun credentialStatusSnapshot(): WalletCredentialStatusSnapshot
    suspend fun refreshCredentialStatuses(credentialIds: List<String>?, mode: CredentialStatusRefreshMode): List<CredentialStatusRefreshResult>
    suspend fun close()

    suspend fun deleteCredential(credentialId: String): Boolean

    suspend fun deleteWallet()

    suspend fun present(
        requestUrl: String,
        did: String?,
        runPolicies: Boolean?,
    ): MobileWalletPresentationResult

    suspend fun previewPresentation(
        requestUrl: String,
    ): MobileWalletPresentationPreviewResult

    suspend fun previewPresentationForClaimReview(requestUrl: String): MobileWalletPresentationPreviewResult =
        previewPresentation(requestUrl)

    suspend fun reviewPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>?,
        did: String?,
    ): MobileWalletPreparedPresentationReview = error("Claim review is not implemented by this test bridge")

    suspend fun preparePaymentConsent(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>?,
        did: String?,
    ): id.walt.wallet2.consent.PreparedPaymentConsent?

    suspend fun submitStatusReviewedPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>?,
        reviewedStatus: Map<String, String>, did: String?, runPolicies: Boolean?, paymentConsentRevision: String?,
    ): MobileWalletPresentationResult = error("Status-reviewed presentation is unavailable")

    suspend fun submitPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>?,
        did: String?,
        runPolicies: Boolean?,
        paymentConsentRevision: String?,
    ): MobileWalletPresentationResult

    suspend fun rejectPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        errorCode: MobileWalletPresentationErrorCode?,
        errorDescription: String?,
    ): MobileWalletPresentationResult

    suspend fun discardPresentationPreview(previewHandle: MobileWalletPresentationPreviewHandle)
}

internal class MobileWalletSdkBridgeOperations(
    private val wallet: MobileWallet,
) : WalletSdkBridgeOperations {
    override suspend fun credentialStatusMaintenanceEnrollment() = wallet.credentialStatusMaintenanceEnrollment()
    override suspend fun setCredentialStatusMaintenance(preference: CredentialStatusMaintenancePreference) =
        wallet.setCredentialStatusMaintenance(preference)
    override suspend fun reconcileCredentialStatusMaintenance(automaticChecks: Boolean, resumePaused: Boolean) =
        wallet.reconcileCredentialStatusMaintenance(automaticChecks, resumePaused)
    override suspend fun invalidateCredentialStatusSnapshot() = wallet.invalidateCredentialStatusSnapshot()
    override suspend fun acknowledgeCredentialStatusNotice(credentialId: String, version: String) =
        wallet.acknowledgeCredentialStatusNotice(credentialId, version)

    override suspend fun attachKeyAttestationProviderResolver(resolver: WalletBridgeKeyAttestationProviderResolver) {
        wallet.attachKeyAttestationProviderResolver(resolver.toKeyAttestationProviderResolver())
    }

    override suspend fun attachKeyAttestationProvider(provider: WalletBridgeKeyAttestationProvider) {
        wallet.attachKeyAttestationProvider(provider.toKeyAttestationProvider())
    }

    override suspend fun proximityPresentationCapabilities(
        configuration: ProximityConfiguration,
    ): ProximityCapabilities = wallet.proximityPresentationCapabilities(configuration)

    override suspend fun startProximityPresentation(
        configuration: ProximityConfiguration,
    ): ProximitySession = wallet.startProximityPresentation(configuration)
    override val signingIdentity: SigningIdentityManager get() = wallet.signingIdentity

    override fun digitalCredentialCapabilities(): MobileWalletDigitalCredentialCapabilities =
        wallet.digitalCredentialCapabilities()

    override suspend fun previewAnnexCPresentation(request: MobileWalletAnnexCRequest): MobileWalletAnnexCPreview =
        wallet.previewAnnexCPresentation(request)

    override suspend fun submitStatusReviewedAnnexCPresentation(submission: MobileWalletAnnexCSubmission, reviewedStatus: Map<String, String>): MobileWalletDigitalCredentialResponse = wallet.submitStatusReviewedAnnexCPresentation(submission, reviewedStatus)

    override suspend fun submitAnnexCPresentation(
        submission: MobileWalletAnnexCSubmission,
    ): MobileWalletDigitalCredentialResponse = wallet.submitAnnexCPresentation(submission)

    override suspend fun keyUseAuthorizationPreflight(
        keyType: MobileWalletKeyType,
        policy: KeyUseAuthorizationPolicy,
    ): KeyUseAuthorizationSupport = wallet.keyUseAuthorizationPreflight(keyType, policy)

    override suspend fun createIssuanceHolderKeys(
        count: Int, keyType: MobileWalletKeyType?, didMethod: String?, policy: KeyUseAuthorizationPolicy?,
    ): List<MobileWalletHolderBinding> = wallet.createIssuanceHolderKeys(count, keyType, didMethod, policy)

    override suspend fun startIssuance(request: MobileWalletIssuanceRequest): WalletIssuanceBatchSession =
        wallet.startIssuance(request)

    override suspend fun issuanceReviewState(sessionId: String): WalletIssuanceReviewState =
        wallet.issuanceReviewState(sessionId)

    override suspend fun beginAuthorizationIssuance(sessionId: String, credentials: List<MobileWalletCredentialSelection>?): WalletIssuanceAuthorization =
        wallet.beginAuthorizationIssuance(sessionId, credentials)

    override suspend fun continuePreAuthorizedIssuance(
        sessionId: String,
        transactionCode: String?,
        credentials: List<MobileWalletCredentialSelection>?,
    ): WalletIssuanceOutcome =
        wallet.continuePreAuthorizedIssuance(sessionId, transactionCode, credentials)

    override suspend fun continueAuthorizationIssuance(
        sessionId: String,
        callbackUri: String,
    ): WalletIssuanceOutcome =
        wallet.continueAuthorizationIssuance(sessionId, callbackUri)

    override suspend fun retryIssuanceSigning(sessionId: String): WalletIssuanceOutcome = wallet.retryIssuanceSigning(sessionId)
    override suspend fun declineIssuanceSigning(sessionId: String): WalletIssuanceOutcome = wallet.declineIssuanceSigning(sessionId)

    override suspend fun cancelIssuance(sessionId: String): WalletIssuanceOutcome =
        wallet.cancelIssuance(sessionId)

    override suspend fun listDeferredIssuance(): List<WalletIssuanceContinuation> = wallet.listDeferredIssuance()

    override suspend fun rejectIssuedCredential(
        notificationId: String,
        accessToken: String,
        credentialIssuerBaseUrl: String?,
        notificationEndpoint: String?,
        eventDescription: String?,
    ) {
        wallet.rejectIssuedCredential(
            notificationId = notificationId,
            accessToken = accessToken,
            credentialIssuerBaseUrl = credentialIssuerBaseUrl,
            notificationEndpoint = notificationEndpoint,
            eventDescription = eventDescription,
        )
    }

    override suspend fun resumeDeferredIssuance(deferredCredentialId: String): WalletIssuanceOutcome =
        wallet.resumeDeferredIssuance(deferredCredentialId)

    override suspend fun credentials(): List<MobileWalletCredential> = wallet.credentials()
    override suspend fun credentialSummaries(): List<WalletCredentialSummary> = wallet.credentialSummaries()
    override suspend fun credentialRead(credentialId: String): MobileWalletCredentialRead? = wallet.credentialRead(credentialId)
    override suspend fun credentialReads(): List<MobileWalletCredentialRead> = wallet.credentialReads()
    override val credentialStatuses: Flow<WalletCredentialStatusSnapshot> get() = wallet.credentialStatuses
    override suspend fun credentialStatusSnapshot(): WalletCredentialStatusSnapshot = wallet.credentialStatusSnapshot()
    override suspend fun refreshCredentialStatuses(credentialIds: List<String>?, mode: CredentialStatusRefreshMode): List<CredentialStatusRefreshResult> =
        wallet.refreshCredentialStatuses(credentialIds, mode)
    override suspend fun close(): Unit = wallet.close()

    override suspend fun deleteCredential(credentialId: String): Boolean =
        wallet.deleteCredential(credentialId)

    override suspend fun deleteWallet() =
        wallet.deleteWallet()

    override suspend fun present(
        requestUrl: String,
        did: String?,
        runPolicies: Boolean?,
    ): MobileWalletPresentationResult =
        wallet.present(
            requestUrl = requestUrl,
            did = did,
            runPolicies = runPolicies,
        )

    override suspend fun previewPresentation(
        requestUrl: String,
    ): MobileWalletPresentationPreviewResult =
        wallet.previewPresentation(requestUrl = requestUrl)

    override suspend fun previewPresentationForClaimReview(requestUrl: String): MobileWalletPresentationPreviewResult =
        wallet.previewPresentationForClaimReview(requestUrl)

    override suspend fun reviewPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>?,
        did: String?,
    ): MobileWalletPreparedPresentationReview = wallet.reviewPresentation(
        previewHandle, selectedCredentialOptions, selectedDisclosureOptions, did)

    override suspend fun preparePaymentConsent(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>?,
        did: String?,
    ): id.walt.wallet2.consent.PreparedPaymentConsent? = wallet.preparePaymentConsent(
        previewHandle, selectedCredentialOptions, selectedDisclosureOptions, did,
    )

    override suspend fun submitStatusReviewedPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>?,
        reviewedStatus: Map<String, String>, did: String?, runPolicies: Boolean?, paymentConsentRevision: String?,
    ): MobileWalletPresentationResult = wallet.submitStatusReviewedPresentation(previewHandle, selectedCredentialOptions, selectedDisclosureOptions, reviewedStatus, did, runPolicies, paymentConsentRevision)

    override suspend fun submitPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        selectedCredentialOptions: List<MobileWalletPresentationCredentialSelection>,
        selectedDisclosureOptions: List<MobileWalletPresentationDisclosureSelection>?,
        did: String?,
        runPolicies: Boolean?,
        paymentConsentRevision: String?,
    ): MobileWalletPresentationResult =
        wallet.submitPresentation(
            previewHandle = previewHandle,
            selectedCredentialOptions = selectedCredentialOptions,
            selectedDisclosureOptions = selectedDisclosureOptions,
            did = did,
            runPolicies = runPolicies,
            paymentConsentRevision = paymentConsentRevision,
        )

    override suspend fun rejectPresentation(
        previewHandle: MobileWalletPresentationPreviewHandle,
        errorCode: MobileWalletPresentationErrorCode?,
        errorDescription: String?,
    ): MobileWalletPresentationResult =
        wallet.rejectPresentation(
            previewHandle = previewHandle,
            errorCode = errorCode,
            errorDescription = errorDescription,
        )

    override suspend fun discardPresentationPreview(previewHandle: MobileWalletPresentationPreviewHandle) =
        wallet.discardPresentationPreview(previewHandle)
}
