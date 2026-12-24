package id.walt.walletdemo.compose.logic

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Release the host's storage handle only after its controllers finish cancellation cleanup. */
fun DemoWallet.sessionScope(owner: CoroutineScope): CoroutineScope {
    val work = SupervisorJob(owner.coroutineContext.job)
    owner.launch(start = CoroutineStart.UNDISPATCHED) {
        withContext(NonCancellable + Dispatchers.Default) {
            work.join()
            close()
        }
    }
    return CoroutineScope(owner.coroutineContext + work)
}

internal open class LazyDemoWallet<Wallet : DemoWallet>(
    private val createWallet: suspend () -> Wallet,
) : DemoWallet {
    private val mutex = Mutex()
    private var wallet: Wallet? = null
    private var closed = false

    protected suspend fun wallet(): Wallet = mutex.withLock { openIfNeeded() }

    private suspend fun openIfNeeded(): Wallet {
        check(!closed) { "Wallet session has ended" }
        return wallet ?: createWallet().also { wallet = it }
    }

    override suspend fun close() {
        mutex.withLock {
            closed = true
            wallet?.close()
            wallet = null
        }
    }

    override val supportsClaimReview: Boolean get() = wallet?.supportsClaimReview == true
    override suspend fun reviewPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        did: String?,
    ) = wallet().reviewPresentation(previewHandle, selectedCredentialOptions, selectedDisclosureOptions, did)
    override suspend fun identityDetails(): WalletDemoIdentityDetails? = wallet().identityDetails()
    override suspend fun identitySetup(): WalletDemoIdentitySetup? = wallet().identitySetup()
    override suspend fun chooseIdentity(choiceId: String) = wallet().chooseIdentity(choiceId)
    override suspend fun cancelIdentity(identityId: String) = wallet().cancelIdentity(identityId)
    override suspend fun resumeSigningIdentity(identityId: String) = wallet().resumeSigningIdentity(identityId)

    override suspend fun bootstrap(signingProtection: WalletDemoSigningProtection): WalletDemoBootstrapResult =
        wallet().bootstrap(signingProtection)

    override suspend fun refreshDigitalCredentialRegistration() = wallet().refreshDigitalCredentialRegistration()

    override suspend fun signingProtectionAvailability(
        signingProtection: WalletDemoSigningProtection,
    ): WalletDemoSigningProtectionAvailability =
        wallet().signingProtectionAvailability(signingProtection)

    override suspend fun reconcileBackgroundStatus(automaticChecks: Boolean, resumePaused: Boolean) =
        mutex.withLock { wallet?.reconcileBackgroundStatus(automaticChecks, resumePaused) }
    override suspend fun setBackgroundStatusPreference(preference: DemoBackgroundStatusPreference) =
        mutex.withLock { wallet?.setBackgroundStatusPreference(preference) }
    override suspend fun invalidateCredentialStatusSnapshot() {
        mutex.withLock { wallet?.invalidateCredentialStatusSnapshot() }
    }

    override fun credentialStatusSnapshots(): Flow<WalletDemoCredentialStatuses> = flow {
        wallet().credentialStatusSnapshots().collect { emit(it) }
    }
    override suspend fun credentialStatusSnapshot(): WalletDemoCredentialStatuses = wallet().credentialStatusSnapshot()
    override suspend fun acknowledgeCredentialStatusNotice(credentialId: String, version: String) =
        wallet().acknowledgeCredentialStatusNotice(credentialId, version)
    override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary = wallet().refreshCredentialStatuses(ids, force)
    override suspend fun submitStatusReviewedPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        reviewedStatus: Map<String, String>, did: String?, paymentConsentRevision: String?,
        statusReviewEpoch: Long?,
    ): WalletDemoOperationResult = wallet().submitStatusReviewedPresentation(previewHandle, selectedCredentialOptions, selectedDisclosureOptions, reviewedStatus, did, paymentConsentRevision, statusReviewEpoch)

    override suspend fun listCredentialSummaries() = wallet().listCredentialSummaries()
    override suspend fun credential(id: String) = wallet().credential(id)
    override suspend fun startIssuance(offerUrl: String, redirectUri: String, did: String?) =
        wallet().startIssuance(offerUrl, redirectUri, did)

    override suspend fun issuanceReviewState(sessionId: String) = wallet().issuanceReviewState(sessionId)

    override suspend fun beginAuthorizationIssuance(sessionId: String, redirectUri: String, credentials: List<WalletDemoCredentialSelection>) =
        wallet().beginAuthorizationIssuance(sessionId, redirectUri, credentials)

    override suspend fun pendingReview(retry: WalletDemoIssuanceRetry) = wallet().pendingReview(retry)
    override suspend fun approveSigning(sessionId: String) = wallet().approveSigning(sessionId)
    override suspend fun declineSigning(sessionId: String) = wallet().declineSigning(sessionId)
    override suspend fun deliveryResults(sessionId: String) = wallet().deliveryResults(sessionId)
    override suspend fun listDeferredIssuance() = wallet().listDeferredIssuance()

    override suspend fun continuePreAuthorizedIssuance(sessionId: String, transactionCode: String?, credentials: List<WalletDemoCredentialSelection>) =
        wallet().continuePreAuthorizedIssuance(sessionId, transactionCode, credentials)

    override suspend fun completeAuthorization(authorizationId: String, callbackUri: String) =
        wallet().completeAuthorization(authorizationId, callbackUri)

    override suspend fun cancelIssuance(sessionId: String) = wallet().cancelIssuance(sessionId)

    override suspend fun discardDeferredIssuance(deferredCredentialId: String) = wallet().discardDeferredIssuance(deferredCredentialId)
    override suspend fun resumeDeferredIssuance(deferredCredentialId: String) =
        wallet().resumeDeferredIssuance(deferredCredentialId)

    override suspend fun previewPresentation(requestUrl: String): WalletDemoPresentationPreviewResult =
        wallet().previewPresentation(requestUrl)

    override suspend fun preparePaymentConsent(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        did: String?,
    ): WalletDemoPaymentConsent? = wallet().preparePaymentConsent(previewHandle, selectedCredentialOptions, selectedDisclosureOptions, did)

    override suspend fun submitPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        did: String?,
        paymentConsentRevision: String?,
    ): WalletDemoOperationResult =
        wallet().submitPresentation(previewHandle, selectedCredentialOptions, selectedDisclosureOptions, did, paymentConsentRevision)

    override suspend fun rejectPresentation(previewHandle: WalletDemoPresentationPreviewHandle) =
        wallet().rejectPresentation(previewHandle)

    override suspend fun discardPresentationPreview(previewHandle: WalletDemoPresentationPreviewHandle) =
        wallet().discardPresentationPreview(previewHandle)

    override suspend fun deleteCredential(credentialId: String): Boolean =
        wallet().deleteCredential(credentialId)

    override suspend fun deleteWallet() {
        mutex.withLock {
            // A reset resumed after process death has no cached handle.
            openIfNeeded().deleteWallet()
            wallet = null
        }
    }
}
