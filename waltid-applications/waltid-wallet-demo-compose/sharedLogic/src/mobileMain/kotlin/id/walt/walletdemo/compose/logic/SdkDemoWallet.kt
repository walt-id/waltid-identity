package id.walt.walletdemo.compose.logic

import id.walt.walletdemo.compose.logic.IssuanceReviewState
import id.walt.walletdemo.compose.logic.toDemoReviewState
import id.walt.wallet2.mobile.WalletFailure
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenanceEnrollment
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenancePreference
import id.walt.wallet2.mobile.issuance.DeferredIssuanceId
import id.walt.wallet2.handlers.PresentationReviewChangedException
import id.walt.wallet2.mobile.issuance.IssuanceHolders
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.issuance.IssuanceAuthorizationId
import id.walt.wallet2.mobile.issuance.IssuanceSessionId
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.migration.MigrationCredentialProfile
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import id.walt.wallet2.mobile.identity.*
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
import id.walt.wallet2.mobile.presentation.PresentationSelection
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import id.walt.wallet2.mobile.presentation.MetadataDisplay
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.PresentationDisclosureSelection
import id.walt.wallet2.mobile.presentation.PresentationPreview
import id.walt.wallet2.mobile.presentation.PresentationPreviewHandle
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationRequestAuthentication
import id.walt.wallet2.mobile.presentation.PresentationResult
import id.walt.wallet2.mobile.proximity.ProximityCapabilities
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import id.walt.wallet2.mobile.proximity.ProximitySession
import id.walt.wallet2.mobile.presentation.PresentationResponseEncryption
import id.walt.wallet2.mobile.presentation.PresentationTransactionData
import id.walt.wallet2.mobile.presentation.VerifierMetadata
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceConfiguration
import id.walt.wallet2.mobile.issuance.KeyAttestationDecision
import id.walt.wallet2.mobile.issuance.WalletProviderConfig
import id.walt.walletdemo.attestation.DemoKeyAttestationProviders
import id.walt.crypto2.keys.KeyOrigin
import id.walt.crypto2.keys.KeySecurityLevel
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.crypto2.keys.KeyUseAuthorizationUnsupportedReason
import id.walt.wallet2.status.CredentialStatusRefreshMode
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import id.waltid.openid4vp.wallet.presentation.SelfIssuedIdTokenSubject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal class SdkDemoWallet(
    private val wallet: Wallet,
    private val warning: () -> String? = { null },
    private val isIos: Boolean = false,
    private val onRegistrationRefreshed: suspend () -> Unit = {},
    private val preferredSigningProtection: WalletDemoSigningProtection = WalletDemoSigningProtection.Biometric,
) : MobileDemoWallet {
    override suspend fun migrationWallet(): Wallet = wallet

    override suspend fun proximityPresentationCapabilities(
        configuration: ProximityConfiguration,
    ): ProximityCapabilities =
        wallet.proximityPresentationCapabilities(configuration)

    override suspend fun startProximityPresentation(
        configuration: ProximityConfiguration,
    ): ProximitySession =
        wallet.startProximityPresentation(configuration)
    private sealed interface IdentityAction {
        data class Create(val option: SigningIdentityCreationOption) : IdentityAction
        data class Backup(val option: SigningIdentityBackupOption) : IdentityAction
        data class Delete(val candidate: SigningIdentityRecoveryCandidate) : IdentityAction
        data class Restore(val option: SigningIdentityRestorationOption) : IdentityAction
    }
    private val identityChoices = mutableMapOf<String, IdentityAction>()

    override suspend fun identityDetails(): WalletDemoIdentityDetails? {
        val identity = checkNotNull((wallet.signingIdentity.state() as? SigningIdentityState.Active)?.identity) {
            "The wallet has no active signing key."
        }
        identityChoices.clear()
        val choices = mutableListOf<WalletDemoIdentityChoice>()
        val providerNames = recoveryProviderNames()
        val recoveryHistory = listOf(identity.recovery) + identity.earlierRecovery
        for (option in wallet.signingIdentity.backupOptions(identity.id)) {
            val id = Uuid.random().toString()
            identityChoices[id] = IdentityAction.Backup(option)
            val recovery = recoveryChoice(option.providerName, option.providerId, option.recoveryAvailability.scope)
            val detail = if (recoveryHistory.any { it.providerId == option.providerId })
                "A copy may already exist at ${providerTitle(option.providerName)} (${option.providerId}). Continuing sends the signing key there again."
            else recovery.detail
            choices += WalletDemoIdentityChoice(id, if (option.recoveryAvailability.scope == RecoveryScope.DeviceTransfer) "Save key for device transfer" else recovery.title, detail, true)
        }
        val discovery = wallet.signingIdentity.discoverRecovery()
        for (candidate in discovery.candidates.filter { it.reference.recordId == identity.id }) {
            val id = Uuid.random().toString()
            identityChoices[id] = IdentityAction.Delete(candidate)
            choices += WalletDemoIdentityChoice(id, "Delete key backup", "${candidate.providerName} (${candidate.reference.providerId})", true, destructive = true)
        }
        return WalletDemoIdentityDetails(storageChoice(identity.storage, false).title, when (identity.keyFacts.origin) {
                KeyOrigin.GENERATED -> "Generated on this device"
                KeyOrigin.IMPORTED -> "Imported"
                KeyOrigin.UNKNOWN -> "Unknown"
            },
            identity.authorization.identityDescription(isIos),
            identity.recovery.description(providerNames), choices, recoveryProviderId = identity.recovery.providerId,
            earlierRecovery = identity.earlierRecovery.map { state ->
                listOfNotNull(state.description(providerNames), state.providerId).joinToString("\n")
            },
            protection = when (identity.keyFacts.securityLevel) {
                KeySecurityLevel.SOFTWARE -> "Software"
                KeySecurityLevel.TRUSTED_ENVIRONMENT -> "Trusted execution environment (TEE)"
                KeySecurityLevel.STRONGBOX -> "StrongBox"
                KeySecurityLevel.SECURE_ENCLAVE -> "Secure Enclave"
                KeySecurityLevel.UNKNOWN -> "Unknown"
            }, providerFailures = discovery.failures.map { "${providerTitle(it.providerName)}: ${it.message}" })
    }

    private suspend fun recoveryProviderNames(): Map<String, String> = try {
        wallet.signingIdentity.recoveryProviderStatuses().associate { it.id to providerTitle(it.displayName) }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { emptyMap() } // The receipt still identifies the destination if its provider is unavailable.

    override suspend fun identitySetup(): WalletDemoIdentitySetup? {
        val setupActions = mutableMapOf<String, IdentityAction>()
        val state = wallet.signingIdentity.state()
        if (state is SigningIdentityState.Active) return null
        if (state is SigningIdentityState.Pending) return when (val action = state.action) {
            SigningIdentityPendingAction.CleanUp -> WalletDemoIdentitySetup.Pending(state.identityId,
                "Setup was interrupted. Cancel to remove unfinished local keys.", false)
            is SigningIdentityPendingAction.RetryBackup -> {
                val id = action.reference.providerId
                val destination = recoveryProviderNames()[id]?.let { "$it ($id)" } ?: id
                WalletDemoIdentitySetup.Pending(state.identityId, listOfNotNull(action.reason?.explanation(),
                    "A copy may already exist at $destination. Retrying can send your signing key there again.").joinToString("\n"),
                    action.reason?.canRetry != false)
            }
        }
        val choices = mutableListOf<WalletDemoKeySetupOption>()
        val unavailableReasons = mutableListOf<String>()
        if (state == SigningIdentityState.Absent) {
            for (intent in SigningIdentityIntent.entries) {
                val options = when (val result = wallet.signingIdentity.creationOptions(intent)) {
                    is SigningIdentityCreationOptions.Available -> result
                    is SigningIdentityCreationOptions.Unavailable -> {
                        unavailableReasons += result.reasons.map { it.explanation() }
                        continue
                    }
                }
                for (option in listOf(options.recommended) + options.alternatives) {
                    val id = Uuid.random().toString()
                    setupActions[id] = IdentityAction.Create(option)
                    val recovery = option.recoveryProviderName?.let { provider ->
                        recoveryChoice(provider, requireNotNull(option.providerId), option.recoveryAvailability?.scope)
                    } ?: WalletDemoKeyChoice("new", "Without a backup",
                        "No recovery backup is created. If the key is lost, credentials using it may need to be issued again.")
                    choices += WalletDemoKeySetupOption(id, recovery,
                        storageChoice(option.storage, option.recoverable), option.authorization.approvalChoice(isIos))
                }
            }
        }
        val discovery = wallet.signingIdentity.discoverRecovery()
        val recoveryUnavailableReasons = discovery.failures.map { "${providerTitle(it.providerName)}: ${it.message}" }.toMutableList()
        for (candidate in discovery.candidates) {
            val options = try { wallet.signingIdentity.restorationOptions(candidate) }
            catch (cause: CancellationException) { throw cause }
            catch (cause: SigningIdentityException) {
                recoveryUnavailableReasons += "${candidate.reference.providerId}: ${cause.reason.explanation()}"
                continue
            }
            catch (cause: Exception) {
                recoveryUnavailableReasons += "${providerTitle(candidate.providerName)}: Could not read this key backup. Try again."
                continue
            }
            for (option in options) {
                val id = Uuid.random().toString()
                setupActions[id] = IdentityAction.Restore(option)
                choices += WalletDemoKeySetupOption(id,
                    WalletDemoKeyChoice("restore:${candidate.reference}", "Restore from ${providerTitle(candidate.providerName)}",
                        "Restore the original signing key. Credentials are not included.\nKey ${CryptographyProvider.Default.get(SHA256).hasher().hash(option.keyId.encodeToByteArray()).toHexString().take(12)}", identifier = option.did ?: option.keyId),
                    storageChoice(option.storage, true), option.authorization.approvalChoice(isIos), restoring = true)
            }
        }
        identityChoices.clear()
        identityChoices.putAll(setupActions)
        return WalletDemoIdentitySetup.Choose(choices, if (state is SigningIdentityState.Unavailable)
            state.reason.explanation()
            else unavailableReasons.takeIf { choices.isEmpty() }?.distinct()?.joinToString("\n"), recoveryStorageNotice = if (isIos)
                "The Secure Enclave cannot restore a key. Recoverable keys use Keychain or the encrypted wallet database." else null,
            recoveryUnavailableReasons = recoveryUnavailableReasons,
            preferredApproval = preferredSigningProtection.approvalChoice(),
            existingKeyUnavailable = state is SigningIdentityState.Unavailable)
    }

    private fun recoveryChoice(provider: String, providerId: String, scope: RecoveryScope?): WalletDemoKeyChoice =
        if (scope == RecoveryScope.DeviceTransfer) WalletDemoKeyChoice("backup:$providerId", "Transfer during Android phone setup",
            "Recover your signing key when copying apps and data to another Android phone. Requires this phone and a supported Android transfer flow. No cloud backup; credentials are not included.")
        else WalletDemoKeyChoice("backup:$providerId", "Back up with ${providerTitle(provider)}",
            "Save a backup of your signing key. Credentials are not included. Saving on this device does not confirm cloud delivery.")

    private fun storageChoice(storage: SigningIdentityKeyStorage, recoverable: Boolean): WalletDemoKeyChoice = when (storage) {
        SigningIdentityKeyStorage.HardwareBacked -> WalletDemoKeyChoice(storage.name,
            if (isIos) "Secure Enclave" else "Hardware required",
            if (isIos) "Generates and uses the key inside the Secure Enclave. This key cannot be restored on another device."
            else if (recoverable) "Imports the recoverable key into secure hardware for signing. Its recovery secret also exists outside that hardware."
            else "Generates and uses the key inside secure hardware. Setup fails if hardware protection is unavailable.")
        SigningIdentityKeyStorage.NativeStorage -> WalletDemoKeyChoice(storage.name,
            if (isIos) "Keychain" else "Android Keystore",
            if (isIos) "The key is stored in the iOS Keychain. Signing takes place outside the Secure Enclave."
            else "The operating system manages the key. Hardware protection is not required.")
        SigningIdentityKeyStorage.EncryptedDatabase -> WalletDemoKeyChoice(storage.name, "Encrypted wallet database",
            "The key is stored in the encrypted wallet database and used for software signing. Hardware protection and system signing prompts are not available.")
    }

    override suspend fun chooseIdentity(choiceId: String) {
        val result = when (val action = identityChoices.remove(choiceId) ?: error("Refresh identity choices before trying again")) {
            is IdentityAction.Backup -> wallet.signingIdentity.backup(action.option)
            is IdentityAction.Delete -> {
                try { wallet.signingIdentity.deleteRecovery(action.candidate) }
                catch (cause: SigningIdentityException) { throw WalletDemoKeyOperationException(cause.reason.explanation()) }
                return
            }
            is IdentityAction.Create -> wallet.signingIdentity.create(action.option)
            is IdentityAction.Restore -> wallet.signingIdentity.restore(action.option)
        }
        checkIdentityResult(result)
    }

    override suspend fun cancelIdentity(identityId: String) { wallet.signingIdentity.cancelPending(identityId) }
    override suspend fun resumeSigningIdentity(identityId: String) { checkIdentityResult(wallet.signingIdentity.resumePending(identityId)) }

    private fun checkIdentityResult(result: SigningIdentityOperationResult) {
        if (result is SigningIdentityOperationResult.Failed) throw WalletDemoKeyOperationException(result.reason.explanation())
    }

    override suspend fun bootstrap(signingProtection: WalletDemoSigningProtection): WalletDemoBootstrapResult =
        (wallet.signingIdentity.state() as? SigningIdentityState.Active)?.identity.let { selected ->
            val result = requireNotNull(selected) { "Open the wallet app and finish setting up your signing key." }
            WalletDemoBootstrapResult(
                keyId = result.keyId,
                did = result.did,
                publicJwk = result.publicJwk,
                signingProtection = result.authorization.toDemoSigningProtection(),
                warning = warning(),
            )
        }

    override suspend fun refreshDigitalCredentialRegistration() {
        wallet.refreshDigitalCredentialRegistration()
        currentCoroutineContext().ensureActive()
        onRegistrationRefreshed()
    }

    override suspend fun signingProtectionAvailability(
        signingProtection: WalletDemoSigningProtection,
    ): WalletDemoSigningProtectionAvailability = when (
        val support = wallet.keyUseAuthorizationPreflight(
            keyUseAuthorizationPolicy = signingProtection.toKeyUseAuthorizationPolicy(),
        )
    ) {
        is KeyUseAuthorizationSupport.Supported -> WalletDemoSigningProtectionAvailability.Available
        is KeyUseAuthorizationSupport.Unsupported -> when (support.reason) {
            KeyUseAuthorizationUnsupportedReason.BiometricNotEnrolled ->
                WalletDemoSigningProtectionAvailability.BiometricNotEnrolled
            KeyUseAuthorizationUnsupportedReason.DeviceCredentialNotSet ->
                WalletDemoSigningProtectionAvailability.DeviceCredentialNotSet
            KeyUseAuthorizationUnsupportedReason.BiometricUnavailable ->
                WalletDemoSigningProtectionAvailability.BiometricUnavailable
            KeyUseAuthorizationUnsupportedReason.UnsupportedCombination ->
                WalletDemoSigningProtectionAvailability.Unsupported
        }
    }

    override suspend fun reconcileBackgroundStatus(automaticChecks: Boolean, resumePaused: Boolean) =
        wallet.reconcileCredentialStatusMaintenance(automaticChecks, resumePaused)?.toDemoEnrollment()

    override suspend fun setBackgroundStatusPreference(preference: DemoBackgroundStatusPreference) =
        wallet.setCredentialStatusMaintenance(CredentialStatusMaintenancePreference.valueOf(preference.name))?.toDemoEnrollment()

    override suspend fun invalidateCredentialStatusSnapshot() = wallet.invalidateCredentialStatusSnapshot()

    override fun credentialStatusSnapshots(): Flow<WalletDemoCredentialStatuses> =
        wallet.credentialStatuses.map { it.toDemoStatuses() }

    override suspend fun credentialStatusSnapshot(): WalletDemoCredentialStatuses =
        wallet.credentialStatusSnapshot().toDemoStatuses()

    override suspend fun acknowledgeCredentialStatusNotice(credentialId: String, version: String) =
        wallet.acknowledgeCredentialStatusNotice(credentialId, version)

    override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary =
        wallet.refreshCredentialStatuses(ids?.toList(),
            if (force) CredentialStatusRefreshMode.FORCE else CredentialStatusRefreshMode.IF_DUE).toDemoSummary()

    override suspend fun listCredentialSummaries(): List<WalletDemoCredential> =
        wallet.credentialSummaries().map { row ->
            WalletDemoCredential(id = row.id, format = row.format, issuer = row.issuer, subject = row.subject,
                label = row.label ?: row.format, addedAt = row.addedAt, metadataJson = row.metadataJson,
                content = CredentialContent.Inventory(row.typeMetadataJson))
        }

    override suspend fun credential(id: String): WalletDemoCredential? = wallet.credentialWithStatus(id)?.credential?.toDemoCredential()

    override suspend fun startIssuance(
        offerUrl: String,
        redirectUri: String,
        did: String?,
    ): WalletDemoIssuanceSession = wallet.startIssuance(
        IssuanceRequest(
            offer = CredentialOfferInput.Uri(offerUrl),
            did = did,
        )
    ).toDemoIssuanceSession()

    override suspend fun issuanceReviewState(sessionId: String): IssuanceReviewState =
        wallet.issuanceReviewState(IssuanceSessionId(sessionId)).toDemoReviewState()

    override suspend fun beginAuthorizationIssuance(sessionId: String, redirectUri: String, credentials: List<WalletDemoCredentialSelection>): WalletDemoIssuanceAuthorization =
        wallet.reviewedOffer<IssuanceSession.AuthorizationCode>(sessionId)
            .beginAuthorization(IssuanceClientRegistration("eudiw-abca", redirectUri), credentials.toIssuanceSelections())
            .let { pending -> WalletDemoIssuanceAuthorization(pending.id.value, pending.request.url, pending.request.state) }

    override suspend fun pendingReview(retry: WalletDemoIssuanceRetry): WalletDemoIssuanceReview? {
        val id = IssuanceSessionId(retry.sessionId)
        return when (retry) {
            is WalletDemoIssuanceRetry.Offer -> wallet.resumeIssuance(id)?.let { offer ->
                val accepted = requireNotNull(offer.acceptedCredentials).associateBy { it.credentialConfigurationId }
                val copies = offer.offer.credentials.associate { credential ->
                    credential.configurationId to when (val holders = accepted[credential.configurationId]?.holders) {
                        is IssuanceHolders.Existing -> holders.bindings.size
                        is IssuanceHolders.NewKeys -> holders.count
                        null -> 0
                    }
                }
                WalletDemoIssuanceReview(offer.toDemoIssuanceSession(), copies)
            }
            is WalletDemoIssuanceRetry.Signing -> wallet.pendingIssuanceSigning(id)?.let { review ->
                val session = review.session
                WalletDemoIssuanceReview(
                    session.offer.toDemoIssuanceSession(session.id, session.batchSize, session.credentialDisplayMetadata),
                    review.remaining.associate { it.target.credentialConfigurationId to it.copies },
                )
            }
        }
    }

    override suspend fun approveSigning(sessionId: String): WalletDemoIssuanceOutcome =
        wallet.retryIssuanceSigning(IssuanceSessionId(sessionId)).toDemoIssuanceOutcome()
    override suspend fun declineSigning(sessionId: String): WalletDemoIssuanceOutcome =
        wallet.declineIssuanceSigning(IssuanceSessionId(sessionId)).toDemoIssuanceOutcome()

    override suspend fun deliveryResults(sessionId: String) = wallet.deliveryResults(sessionId)

    override suspend fun listDeferredIssuance(): List<WalletDemoDeferredCredential> =
        wallet.listDeferredIssuance().map { it.toDemoDeferredCredential() }


    override suspend fun continuePreAuthorizedIssuance(
        sessionId: String,
        transactionCode: String?,
        credentials: List<WalletDemoCredentialSelection>,
    ): WalletDemoIssuanceOutcome =
        wallet.acceptDemoOffer(sessionId, transactionCode, credentials)

    override suspend fun completeAuthorization(
        authorizationId: String,
        callbackUri: String,
    ): WalletDemoIssuanceOutcome =
        wallet.completeAuthorization(IssuanceAuthorizationId(authorizationId), callbackUri).toDemoIssuanceOutcome()

    override suspend fun cancelIssuance(sessionId: String): WalletDemoIssuanceOutcome =
        wallet.cancelIssuance(IssuanceSessionId(sessionId)).toDemoIssuanceOutcome()

    override suspend fun discardDeferredIssuance(deferredCredentialId: String) =
        wallet.discardDeferredIssuance(DeferredIssuanceId(deferredCredentialId))

    override suspend fun resumeDeferredIssuance(deferredCredentialId: String): WalletDemoIssuanceOutcome =
        wallet.resumeDeferredIssuance(DeferredIssuanceId(deferredCredentialId)).toDemoIssuanceOutcome()

    override suspend fun previewPresentation(requestUrl: String): WalletDemoPresentationPreviewResult =
        wallet.previewPresentation(requestUrl).toDemoPreviewResult()

    override val supportsClaimReview: Boolean get() = true

    override suspend fun reviewPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        did: String?,
    ): WalletDemoPreparedClaimReview {
        val review = wallet.reviewPresentation(
            PresentationPreviewHandle(previewHandle.value),
            PresentationSelection(
                credentials = selectedCredentialOptions.map { PresentationCredentialSelection(it.queryId, it.credentialId) },
                disclosures = selectedDisclosureOptions.map { PresentationDisclosureSelection(it.queryId, it.credentialId, it.path) },
            ),
            did,
        )
        val statuses = review.statuses.toDemoStatuses()
        return review.claims.toDemoClaimReview(review.transactions).copy(retained = WalletDemoRetainedPresentation(statuses) {
            try {
                wallet.submitPresentation(review).toDemoOperationResult(WalletDisplayText.PresentationSent)
            } catch (_: CredentialStatusReviewChangedException) {
                throw WalletDemoStatusReviewChanged()
            } catch (_: PresentationReviewChangedException) {
                throw WalletDemoPresentationReviewChanged()
            }
        })
    }

    override suspend fun discardPresentationPreview(previewHandle: WalletDemoPresentationPreviewHandle) =
        wallet.discardPresentationPreview(PresentationPreviewHandle(previewHandle.value))

    override suspend fun rejectPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
    ): WalletDemoOperationResult =
        wallet.rejectPresentation(
            previewHandle = PresentationPreviewHandle(previewHandle.value),
        ).toDemoOperationResult(
            successMessage = WalletDisplayText.PresentationRejected,
        )

    override suspend fun deleteCredential(credentialId: String): Boolean =
        wallet.deleteCredential(credentialId)

    override suspend fun close() = wallet.close()

    override suspend fun deleteWallet() {
        try {
            wallet.deleteLocalData()
        } catch (busy: id.walt.wallet2.mobile.WalletStorageInUseException) {
            throw DemoWalletStorageInUse(busy)
        }
    }

    private fun CredentialStatusMaintenanceEnrollment.toDemoEnrollment() =
        DemoBackgroundStatusEnrollment(DemoBackgroundStatusPreference.valueOf(preference.name), binding)
}

/** Additional choices are preflighted by the existing signing-identity setup on each platform. */
internal fun WalletDemoSigningProtectionMode.alternativeAuthorizations(): List<KeyUseAuthorizationPolicy> =
    WalletDemoSigningProtection.entries
        .filter { it != defaultSelection && allows(it) }
        .map { it.toKeyUseAuthorizationPolicy() }

internal fun WalletDemoSigningProtection.toKeyUseAuthorizationPolicy(): KeyUseAuthorizationPolicy = when (this) {
    WalletDemoSigningProtection.None -> KeyUseAuthorizationPolicy.None
    WalletDemoSigningProtection.Biometric -> KeyUseAuthorizationPolicy.BiometricTimedReuse(timeoutSeconds = 10)
    WalletDemoSigningProtection.BiometricPerUse -> KeyUseAuthorizationPolicy.BiometricCurrentSet
}

internal fun KeyUseAuthorizationPolicy.toDemoSigningProtection(): WalletDemoSigningProtection = when (this) {
    KeyUseAuthorizationPolicy.None -> WalletDemoSigningProtection.None
    KeyUseAuthorizationPolicy.BiometricCurrentSet -> WalletDemoSigningProtection.BiometricPerUse
    is KeyUseAuthorizationPolicy.BiometricTimedReuse -> {
        check(timeoutSeconds == 10) {
            "Wallet key uses an unsupported biometric signing timeout: $timeoutSeconds seconds"
        }
        WalletDemoSigningProtection.Biometric
    }
    KeyUseAuthorizationPolicy.BiometricAny,
    is KeyUseAuthorizationPolicy.DeviceCredential,
    is KeyUseAuthorizationPolicy.BiometricOrDeviceCredential -> error(
        "Wallet key uses an unsupported per-operation biometric signing policy",
    )
}

private fun PresentationResult.toDemoOperationResult(
    successMessage: String,
): WalletDemoOperationResult =
    when (this) {
        is PresentationResult.OpenUrl -> WalletDemoOperationResult.Success(
            successMessage,
            WalletDemoPresentationContinuation.Url(url, deliverBefore),
        )

        is PresentationResult.SubmitForm -> WalletDemoOperationResult.Success(
            successMessage,
            WalletDemoPresentationContinuation.FormPostHtml(html, deliverBefore),
        )

        is PresentationResult.Acknowledged -> {
            val redirect = redirectUrl
            if (redirect != null && !redirect.startsWith("https://", ignoreCase = true)) {
                WalletDemoOperationResult.Failure("Response delivered. This app cannot open the verifier continuation.")
            } else {
                WalletDemoOperationResult.Success(successMessage, redirect?.let { WalletDemoPresentationContinuation.Url(it) })
            }
        }

        is PresentationResult.HttpError -> WalletDemoOperationResult.Failure("The verifier rejected the response (HTTP $statusCode).")
        is PresentationResult.Unconfirmed -> WalletDemoOperationResult.Failure("The verifier may have received this response. Check with the verifier before trying again.")
    }

private suspend inline fun <reified T : IssuanceSession> Wallet.reviewedOffer(sessionId: String): T {
    val session = try {
        resumeIssuance(IssuanceSessionId(sessionId))
    } catch (error: Exception) {
        val failure = WalletFailure.classify(error)
        if (failure == WalletFailure.storage) throw ReviewedOfferReadFailure(failure.userMessage)
        if (failure != WalletFailure.issuanceOutcomeUncertain) throw error
        throw ReviewedOfferUnavailable(WalletDemoIssuanceOutcome.Failed(
            failure.userMessage, kind = WalletDemoIssuanceFailureKind.RemoteOutcomeUncertain,
        ))
    }
    return session as? T ?: throw ReviewedOfferUnavailable()
}

suspend fun Wallet.acceptDemoOffer(
    sessionId: String,
    transactionCode: String?,
    credentials: List<WalletDemoCredentialSelection>,
): WalletDemoIssuanceOutcome {
    val offer = reviewedOffer<IssuanceSession.PreAuthorized>(sessionId)
    val selected = credentials.toIssuanceSelections()
    return offer.accept(transactionCode, selected, clientId = "eudiw-abca".takeIf { offer.requiresClientId(selected) })
        .toDemoIssuanceOutcome()
}

internal fun DemoWalletConfig.migrationProfiles(): List<MigrationCredentialProfile> =
    migrationProfilesJson?.let { kotlinx.serialization.json.Json.decodeFromString<List<MigrationCredentialProfile>>(it) }.orEmpty()

internal fun DemoWalletConfig.issuanceConfiguration(preferences: WalletDemoProviderPreferences): IssuanceConfiguration {
    val demoAttesters = DemoKeyAttestationProviders()
    return IssuanceConfiguration(
        developmentHttpOrigins = developmentHttpOrigins,
        migrationProfiles = migrationProfiles(),
        walletProvider = {
            preferences.providerForIssuance()?.let { provider ->
                WalletProviderConfig(provider.baseUrl, provider.servicePath, bearerToken = { preferences.session(provider) })
            }
        },
        keyAttestation = { issuer ->
            demoAttesters.resolve(issuer)?.let { KeyAttestationDecision.Custom(it) } ?: KeyAttestationDecision.WalletProvider
        },
    )
}

internal fun PresentationPreviewResult.toDemoPreviewResult(): WalletDemoPresentationPreviewResult =
    when (this) {
        is PresentationPreviewResult.Ready ->
            WalletDemoPresentationPreviewResult.Ready(preview.toDemoPreview())

        is PresentationPreviewResult.Invalid ->
            WalletDemoPresentationPreviewResult.Invalid(
                WalletDemoPresentationError(
                    requestEvidence = request.requestAuthentication.toDemoEvidence(request.verifierMetadata),
                    previewHandle = WalletDemoPresentationPreviewHandle(previewHandle.value, previewHandle.historyEntryId),
                    verifierMetadata = request.verifierMetadata?.toDemoMetadata(),
                    clientId = request.clientId,
                    responseUri = request.responseUri,
                    state = request.state,
                    nonce = request.nonce,
                    responseEncryption = request.responseEncryption.toDemoResponseEncryption(),
                    transactionData = emptyList(),
                    errorCode = errorCode.errorCode,
                    message = message,
                )
            )
    }

private fun PresentationRequestAuthentication.toDemoEvidence(metadata: VerifierMetadata?) =
    WalletDemoRequestEvidence(
        signatureVerified = this is PresentationRequestAuthentication.Authenticated,
        detailsFromRegistration = metadata?.fromRegistration == true,
    )

private fun PresentationPreview.toDemoPreview(): WalletDemoPresentationPreview =
    WalletDemoPresentationPreview(
        previewHandle = WalletDemoPresentationPreviewHandle(previewHandle.value, previewHandle.historyEntryId),
        requiresPaymentConsent = request.transactionData.any { it.type == "urn:eudi:sca:payment:1" } && credentialOptions.any { it.credential.format == "dc+sd-jwt" },
        requestEvidence = request.requestAuthentication.toDemoEvidence(request.verifierMetadata),
        verifierMetadata = request.verifierMetadata?.toDemoMetadata(),
        clientId = request.clientId,
        responseUri = request.responseUri,
        state = request.state,
        nonce = request.nonce,
        responseEncryption = request.responseEncryption.toDemoResponseEncryption(),
        transactionData = request.transactionData.toDemoTransactionDataGroups(),
        credentialOptions = credentialOptions.map { it.toDemoCredentialOption() },
        credentialRequirements = credentialRequirements.map { it.toDemoCredentialRequirement() },
    )

internal fun List<PresentationTransactionData>.toDemoTransactionDataGroups(): List<ClaimGroup> =
    CredentialDisplayNormalizer.transactionDataGroups(
        map { item ->
            WalletDemoTransactionDataItem(
                type = item.type,
                displayName = item.displayName,
                credentialQueryIds = item.credentialQueryIds,
                detailsJson = item.detailsJson,
            )
        }
    )

private fun PresentationResponseEncryption.toDemoResponseEncryption(): WalletDemoResponseEncryption =
    when (this) {
        PresentationResponseEncryption.NotRequired -> WalletDemoResponseEncryption.NotRequired
        is PresentationResponseEncryption.Required -> WalletDemoResponseEncryption.Required(
            keyManagementAlgorithm = keyManagementAlgorithm,
            contentEncryptionAlgorithm = contentEncryptionAlgorithm,
            verifierKeyId = verifierKeyId,
            verifierKeyThumbprint = verifierKeyThumbprint,
        )
    }

internal fun MetadataDisplay.toDemoMetadataDisplay(): WalletDemoMetadataDisplay =
    WalletDemoMetadataDisplay(
        name = name,
        logoUri = logoUri,
        logoAltText = logoAltText,
        description = description,
        backgroundColor = backgroundColor,
        backgroundImageUri = backgroundImageUri,
        textColor = textColor,
    )

internal fun VerifierMetadata.toDemoMetadata(): WalletDemoVerifierMetadata =
    WalletDemoVerifierMetadata(
        display = display?.toDemoMetadataDisplay(),
        clientUri = clientUri,
        policyUri = policyUri,
        termsOfServiceUri = termsOfServiceUri,
    )

private fun KeyUseAuthorizationPolicy.approvalChoice(isIos: Boolean): WalletDemoKeyChoice = when (this) {
    KeyUseAuthorizationPolicy.None -> WalletDemoSigningProtection.None.approvalChoice()
    KeyUseAuthorizationPolicy.BiometricCurrentSet -> WalletDemoSigningProtection.BiometricPerUse.approvalChoice()
    is KeyUseAuthorizationPolicy.BiometricTimedReuse -> if (timeoutSeconds == 10)
        WalletDemoSigningProtection.Biometric.approvalChoice() else WalletDemoKeyChoice(toString(), "Biometrics with timed approval", identityDescription(isIos))
    KeyUseAuthorizationPolicy.BiometricAny -> WalletDemoKeyChoice(toString(), "Current and future biometrics", identityDescription(isIos))
    is KeyUseAuthorizationPolicy.DeviceCredential -> WalletDemoKeyChoice(toString(), if (isIos) "Device passcode" else "Device screen lock", identityDescription(isIos))
    is KeyUseAuthorizationPolicy.BiometricOrDeviceCredential -> WalletDemoKeyChoice(toString(), if (isIos) "Biometrics or device passcode" else "Biometrics or screen lock", identityDescription(isIos))
}

private fun KeyUseAuthorizationPolicy.identityDescription(isIos: Boolean): String = when (this) {
    KeyUseAuthorizationPolicy.None -> "Signing does not require system approval."
    KeyUseAuthorizationPolicy.BiometricCurrentSet -> "Approve each signature with biometrics. Changing enrolled biometrics makes this key unusable."
    KeyUseAuthorizationPolicy.BiometricAny -> "Approve each use with biometrics, including newly enrolled biometrics. Security changes can still make the key unavailable."
    is KeyUseAuthorizationPolicy.BiometricTimedReuse -> biometricTimedApprovalDescription(timeoutSeconds)
    is KeyUseAuthorizationPolicy.DeviceCredential -> (if (isIos) "Approve signing with the device passcode. " else "Approve signing with the device PIN, pattern, or password. ") + approvalReuse(timeoutSeconds)
    is KeyUseAuthorizationPolicy.BiometricOrDeviceCredential -> (if (isIos) "Approve signing with biometrics or the device passcode. " else "Approve signing with biometrics or the device PIN, pattern, or password. ") + approvalReuse(timeoutSeconds)
}

private fun durationSeconds(seconds: Int): String = if (seconds == 1) "1 second" else "$seconds seconds"

private fun approvalReuse(seconds: Int): String = if (seconds == 0) "Approval is required for each use." else "The system may reuse that approval for ${durationSeconds(seconds)}."

private val SigningIdentityRecoveryState.providerId: String?
    get() = when (this) {
        SigningIdentityRecoveryState.Disabled -> null
        is SigningIdentityRecoveryState.SubmissionUncertain -> reference.providerId
        is SigningIdentityRecoveryState.Submitted -> reference.providerId
        is SigningIdentityRecoveryState.Recovered -> reference.providerId
        is SigningIdentityRecoveryState.RemovalRequested -> reference.providerId
    }

private fun SigningIdentityRecoveryState.description(names: Map<String, String>): String {
    val provider = providerId?.let { names[it] ?: it }
    return when (this) {
        SigningIdentityRecoveryState.Disabled -> "No key backup recorded here."
        is SigningIdentityRecoveryState.SubmissionUncertain -> "A copy may have reached $provider. Check before retrying."
        is SigningIdentityRecoveryState.Submitted -> if (receipt == RecoveryReceipt.AcceptedLocally)
            "$provider accepted a local copy. Delivery to another device is unconfirmed."
        else "$provider confirmed a backup."
        is SigningIdentityRecoveryState.Recovered -> "Signing key restored from $provider."
        is SigningIdentityRecoveryState.RemovalRequested -> when (receipt) {
            null -> "Deletion at $provider is uncertain. Check the provider."
            RecoveryReceipt.AcceptedLocally -> "$provider accepted the deletion locally. Other devices may still hold copies."
            RecoveryReceipt.ConfirmedByProvider -> "$provider confirmed deletion. Keys already restored on other devices remain usable."
        }
    }
}

private fun providerTitle(name: String): String = if (name == "iCloud Keychain recovery") "iCloud Keychain" else name

internal val SigningIdentityFailure.canRetry: Boolean
    get() = this !in setOf(SigningIdentityFailure.ProviderConflict, SigningIdentityFailure.ProviderRejected,
        SigningIdentityFailure.InvalidRecoveryRecord, SigningIdentityFailure.UnsupportedPolicy,
        SigningIdentityFailure.ExistingIdentity, SigningIdentityFailure.KeyUnavailable)

internal fun SigningIdentityFailure.explanation(): String = when (this) {
    SigningIdentityFailure.UnsupportedPolicy -> "This device cannot use the selected protection. Choose another supported option."
    SigningIdentityFailure.StaleOption -> "Options changed. Review your selection."
    SigningIdentityFailure.KeyUnavailable -> "The signing key is unavailable."
    SigningIdentityFailure.RecoveryRecordMissing -> "This backup is no longer available. Check the account and refresh."
    SigningIdentityFailure.BiometricUnavailable -> "Check biometric availability on this device."
    SigningIdentityFailure.BiometricNotEnrolled -> "Enroll a biometric before selecting this option."
    SigningIdentityFailure.DeviceCredentialNotSet -> "Set a device screen lock before selecting this option."
    SigningIdentityFailure.InvalidRecoveryRecord -> "Cannot verify this backup. No replacement key was created. Choose another backup."
    SigningIdentityFailure.AuthorizationNotCompleted -> "Signing approval was not completed. Try again and approve the system prompt."
    SigningIdentityFailure.NativeOperationFailed -> "The key operation failed. Protection is unchanged."
    SigningIdentityFailure.ProviderUnavailable -> "Backup provider unavailable. Try again later."
    SigningIdentityFailure.ExistingIdentity -> "A signing key is already active or being set up. Complete or cancel that setup first."
    SigningIdentityFailure.ProviderInteractionRequired -> "Unlock or sign in to your backup provider, then retry setup."
    SigningIdentityFailure.ProviderRejected -> "The backup provider rejected this request. Check its access and storage settings, or choose another backup option."
    SigningIdentityFailure.ProviderConflict -> "An existing backup uses this identifier and remains unchanged. Choose another destination."
    SigningIdentityFailure.ProviderConfirmationPending -> "Backup unconfirmed. Check again later to continue with the same key."
}

fun id.walt.wallet2.mobile.presentation.ReviewedPresentationClaims.toDemoClaimReview(
    transactions: List<id.walt.wallet2.mobile.presentation.ReviewedTransaction>,
) =
    WalletDemoPreparedClaimReview(credentials.map { contribution ->
        WalletDemoCredentialClaims(contribution.queryId, contribution.credentialId, contribution.format,
            contribution.claimsJson, contribution.wholeCredential, contribution.locations.map { location ->
                WalletDemoClaimLocation(location.sourcePathJson, location.receivedPathJson,
                    location.sharedBy, location.alwaysCarried, location.isBinary, location.intentToRetain)
            })
    }, transactions = CredentialDisplayNormalizer.transactionDataGroups(transactions.map { item ->
        WalletDemoTransactionDataItem(
            type = item.type,
            displayName = item.displayName,
            credentialQueryIds = emptyList(),
            detailsJson = if (item.payment == null) item.detailsJson else "{}",
            authorizer = WalletDemoPresentationCredentialSelection(item.authorizer.queryId, item.authorizer.credentialId),
        )
    }), payment = transactions.singleOrNull { it.isMdocPayment || it.payment != null }?.let { item ->
        item.payment?.let { WalletDemoPaymentReview.Ready(it.toDemoPaymentConsent()) }
            ?: WalletDemoPaymentReview.Mdoc(item.requiresUnsignedRequestWarning)
    } ?: WalletDemoPaymentReview.NotRequired, signInIdentity = when (val identity = idTokenSubject) {
        is SelfIssuedIdTokenSubject.Did -> WalletDemoSignInIdentity.Did(identity.subject, identity.keyId)
        is SelfIssuedIdTokenSubject.JwkThumbprint -> WalletDemoSignInIdentity.JwkThumbprint(identity.subject, identity.publicKeyJwk)
        null -> null
    })
