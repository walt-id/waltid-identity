package id.walt.walletdemo.compose.logic

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

enum class DemoBackgroundStatusPreference { OFF, PAUSED, ENABLED }

class DemoBackgroundStatusEnrollment(
    val preference: DemoBackgroundStatusPreference,
    val binding: String?,
)

interface DemoWallet {
    suspend fun reconcileBackgroundStatus(automaticChecks: Boolean, resumePaused: Boolean = false): DemoBackgroundStatusEnrollment? = null
    suspend fun setBackgroundStatusPreference(preference: DemoBackgroundStatusPreference): DemoBackgroundStatusEnrollment? = null
    suspend fun invalidateCredentialStatusSnapshot() {}
    /** Releases host-owned resources when this wallet instance leaves its session. */
    suspend fun close() {}
    fun credentialStatusSnapshots(): Flow<WalletDemoCredentialStatuses> = emptyFlow()
    suspend fun credentialStatusSnapshot(): WalletDemoCredentialStatuses = WalletDemoCredentialStatuses()
    suspend fun acknowledgeCredentialStatusNotice(credentialId: String, version: String) {}
    suspend fun refreshCredentialStatuses(ids: Set<String>? = null, force: Boolean = false): WalletDemoStatusRefreshSummary =
        WalletDemoStatusRefreshSummary(0, 0, 0, 0)
    suspend fun submitStatusReviewedPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        reviewedStatus: Map<String, String>,
        did: String? = null,
        paymentConsentRevision: String? = null,
        statusReviewEpoch: Long? = null,
    ): WalletDemoOperationResult {
        val snapshot = credentialStatusSnapshot()
        if (statusReviewEpoch != null && statusReviewEpoch != snapshot.reviewEpoch) throw WalletDemoStatusReviewChanged()
        val latest = snapshot.credentials
        if (selectedCredentialOptions.any {
                val revision = reviewedStatus[it.credentialId]
                revision.isNullOrBlank() || latest[it.credentialId]?.advisoryRevision != revision
            }) throw WalletDemoStatusReviewChanged()
        return submitPresentation(previewHandle, selectedCredentialOptions, selectedDisclosureOptions, did, paymentConsentRevision)
    }

    /** Returns null only when this wallet does not support identity management. */
    suspend fun identityDetails(): WalletDemoIdentityDetails? = null
    suspend fun identitySetup(): WalletDemoIdentitySetup? = null
    suspend fun chooseIdentity(choiceId: String): Unit = error("Identity choices are unavailable")
    suspend fun cancelIdentity(identityId: String): Unit = error("Identity recovery is unavailable")
    suspend fun resumeSigningIdentity(identityId: String): Unit = error("Identity recovery is unavailable")

    suspend fun bootstrap(signingProtection: WalletDemoSigningProtection): WalletDemoBootstrapResult
    /** Refreshes the platform index independently of local card readiness; web hosts have no index. */
    suspend fun refreshDigitalCredentialRegistration() {}
    suspend fun signingProtectionAvailability(
        signingProtection: WalletDemoSigningProtection,
    ): WalletDemoSigningProtectionAvailability
    suspend fun listCredentials(): List<WalletDemoCredential>
    suspend fun approveSigning(sessionId: String): WalletDemoIssuanceOutcome = error("Signing approval unavailable")
    suspend fun declineSigning(sessionId: String): WalletDemoIssuanceOutcome = error("Signing decline unavailable")
    suspend fun listDeferredIssuance(): List<WalletDemoDeferredCredential>
    suspend fun startIssuance(offerUrl: String, redirectUri: String, did: String?): WalletDemoIssuanceSession
    suspend fun beginAuthorizationIssuance(
        sessionId: String,
        credentials: List<WalletDemoCredentialSelection>,
    ): WalletDemoIssuanceAuthorization
    suspend fun continuePreAuthorizedIssuance(
        sessionId: String,
        transactionCode: String?,
        credentials: List<WalletDemoCredentialSelection>,
    ): WalletDemoIssuanceOutcome
    suspend fun continueAuthorizationIssuance(
        sessionId: String,
        callbackUri: String,
    ): WalletDemoIssuanceOutcome
    suspend fun cancelIssuance(sessionId: String): WalletDemoIssuanceOutcome
    /**
     * Posts OpenID4VCI `credential_deleted` for a credential fetched but not stored.
     * Session-based offer decline has no `notification_id` yet and can leave this unimplemented.
     */
    suspend fun rejectIssuedCredential(
        notificationId: String,
        accessToken: String,
        credentialIssuerBaseUrl: String? = null,
        notificationEndpoint: String? = null,
        eventDescription: String? = null,
    ) {
    }
    suspend fun resumeDeferredIssuance(deferredCredentialId: String): WalletDemoIssuanceOutcome
    suspend fun previewPresentation(requestUrl: String): WalletDemoPresentationPreviewResult
    val supportsClaimReview: Boolean get() = false
    suspend fun reviewPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        did: String?,
    ): WalletDemoPreparedClaimReview = error("Selection-aware claim review is unavailable on this wallet")
    /** Only requested for a preview identified as an SD-JWT TS-12 payment by the mobile adapter. */
    suspend fun preparePaymentConsent(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        did: String?,
    ): WalletDemoPaymentConsent? = error("Payment consent is unavailable on this wallet")
    suspend fun submitPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        did: String? = null,
        paymentConsentRevision: String? = null,
    ): WalletDemoOperationResult
    suspend fun rejectPresentation(previewHandle: WalletDemoPresentationPreviewHandle): WalletDemoOperationResult
    suspend fun discardPresentationPreview(previewHandle: WalletDemoPresentationPreviewHandle)
    suspend fun deleteCredential(credentialId: String): Boolean
    suspend fun deleteWallet()

    /**
     * Web hosts persist authorization-code issuance across a full-page issuer redirect.
     * Mobile keeps the session in memory, so the default is no pending session.
     */
    fun pendingAuthorizationIssuance(): WalletDemoIssuanceSession? = null
}

/** Optional indexed reads for hosts that load card details on demand. */
interface DemoWalletInventory {
    suspend fun listCredentialSummaries(): List<WalletDemoCredential>
    suspend fun credential(id: String): WalletDemoCredential?
}

internal suspend fun DemoWallet.listCredentialSummaries(): List<WalletDemoCredential> =
    if (this is DemoWalletInventory) this.listCredentialSummaries() else listCredentials()

internal suspend fun DemoWallet.credential(id: String): WalletDemoCredential? =
    if (this is DemoWalletInventory) this.credential(id) else listCredentials().firstOrNull { it.id == id }
