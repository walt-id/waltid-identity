package id.walt.walletdemo.compose.logic

import id.walt.walletdemo.compose.logic.presentation.WalletDemoPresentationController

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration

class WalletDemoController(
    private val wallet: DemoWallet,
    private val pinStore: DemoPinStore,
    private val biometricAuthenticator: DemoBiometricAuthenticator = UnavailableDemoBiometricAuthenticator,
    private val signingProtectionMode: WalletDemoSigningProtectionMode = WalletDemoSigningProtectionMode.Optional,
    private val signingProtectionStore: WalletDemoSigningProtectionStore =
        InMemoryWalletDemoSigningProtectionStore(),
    private val sharingSettings: DemoSharingSettingsStore = InMemoryDemoSharingSettingsStore(),
    private val skipPin: Boolean = false,
    private val canOpenExternalRequest: () -> Boolean = { true },
    private val issuanceRedirectUri: String = "openid://",
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val statusNow: () -> Instant = { Clock.System.now() },
    private val reconcileBackgroundStatusSchedule: (suspend (String?) -> Unit)? = null,
    initialForeground: Boolean = true,
    private val batchSuggestion: WalletBatchSuggestion? = null,
    private val clearStatusNotification: () -> Unit = {},
    private val walletProviderPreferences: WalletDemoProviderPreferences? = null,
) {
    private val backgroundStatusMutex = Mutex()
    private val statusReaderMutex = Mutex()
    private val statusRefreshJobs = MutableStateFlow<Set<Job>>(emptySet())
    private val walletProviderMutex = Mutex()
    val supportsBackgroundStatusChecks: Boolean get() = reconcileBackgroundStatusSchedule != null

    private var credentialStatusRefreshJob: Job? = null
    private var automaticStatusRefreshJob: Job? = null
    private var credentialStatusRefreshSequence = 0L
    private var credentialStatusRefreshToken: Any? = null
    private data class StatusReviewOwner(val handle: WalletDemoPresentationPreviewHandle, val navigationKey: Int) {
        fun matches(state: WalletDemoUiState): Boolean = state.presentationPreview?.previewHandle == handle &&
            state.presentationNavigationResetKey == navigationKey && state.auth == WalletAuthState.Unlocked
    }
    private var statusReviewOwner: StatusReviewOwner? = null
    private val foregroundSession = MutableStateFlow(if (initialForeground) Any() else null)
    private data class StatusObservationOwner(val foreground: Any, val walletContext: Long)
    private val reconciledStatusOwner = MutableStateFlow<StatusObservationOwner?>(null)
    private val externalStatusReview = MutableStateFlow(false)
    private data class AutomaticStatusCheck(val at: Instant, val inventory: Set<String>)
    private val automaticStatusCheck = MutableStateFlow<AutomaticStatusCheck?>(null)
    private data class StatusCheckSchedule(val at: Instant, val inventory: Set<String>)
    private val announcedCredentialStatuses = mutableMapOf<String, String>()
    private val pendingCredentialStatusNotices = mutableSetOf<String>()
    private var walletResetJob: Job? = null
    private var bootstrapJob: Job? = null
    private var registrationJob: Job? = null
    private var loadingCancellationJob: Job? = null
    private val loadingGeneration = MutableStateFlow(0L)
    private var receiveJob: Job? = null
    private var storeRefreshJob: Job? = null
    private sealed interface ActiveIssuance {
        val session: WalletDemoIssuanceSession?

        class Reviewing(override val session: WalletDemoIssuanceSession) : ActiveIssuance

        // After recreation only the browser reference survives until the SDK returns the outcome.
        class AwaitingBrowserReturn(
            override val session: WalletDemoIssuanceSession?, val authorizationId: String,
        ) : ActiveIssuance

        class Submitted(override val session: WalletDemoIssuanceSession?) : ActiveIssuance
    }

    private val issuanceSession = MutableStateFlow<ActiveIssuance?>(null)
    private var pendingAuthorizationCallback: String? = null
    private val _state = MutableStateFlow(initialState())
    private val presentation = WalletDemoPresentationController(
        wallet, _state, scope, dispatcher, foregroundSession, ::installCredentialStatuses, ::setOperationError,
    )
    val state: StateFlow<WalletDemoUiState> = _state.asStateFlow()
    private var statusHideJob: Job? = null
    private var biometricSigningAvailabilityJob: Job? = null
    private var foregroundSequence = 0L
    private var lastWarnedForegroundSequence: Long? = null

    private fun initialState(): WalletDemoUiState {
        val providerChoice = walletProviderPreferences?.load()
        val access = WalletAccessController.initialState(pinStore, biometricAuthenticator, skipPin)
        return WalletDemoUiState(
            access = access,
            session = if (providerChoice == WalletDemoProviderRecord.Resetting) WalletSessionState.Resetting()
                else WalletSessionState.NotBootstrapped,
            walletProviderSetup = walletProviderPreferences
                ?.takeIf { providerChoice == null || providerChoice.isSetup }
                ?.let { it.setup(providerChoice) },
            walletProvider = walletProviderPreferences?.providerFor(providerChoice),
            signingProtectionMode = signingProtectionMode,
            selectedSigningProtection = signingProtectionMode.resolve(signingProtectionStore.load()),
            showDcApiPresentationPreview = sharingSettings.showDcApiPresentationPreview(),
            proximityTransportProfile = sharingSettings.proximityTransportProfile(),
            proximityApprovalMode = sharingSettings.proximityApprovalMode(),
            pinLockEnabled = !skipPin,
            automaticCredentialStatusChecks = sharingSettings.automaticCredentialStatusChecks(),
        )
    }

    init {
        scope.launch(dispatcher) {
            state.collect { current ->
                statusReviewOwner?.takeUnless { it.matches(current) }?.let(::cancelReviewStatusRefresh)
            }
        }
        scope.launch(dispatcher) {
            combine(state, foregroundSession, ::statusObservationOwner)
                .distinctUntilChanged().collectLatest { owner ->
                    if (owner == null) {
                        credentialStatusRefreshJob?.cancel()
                        _state.update { it.copy(credentialStatuses = it.credentialStatuses.copy(readState = it.credentialStatuses.readState.awaitingRead)) }
                        return@collectLatest
                    }
                    coroutineScope {
                        if (supportsBackgroundStatusChecks) launch { reconcileBackgroundStatusEnrollment(owner) }
                        else checkCredentialStatuses(force = false)
                        while (currentCoroutineContext().isActive) {
                            try {
                                statusReaderMutex.withLock {
                                    if (statusObservationOwner() != owner) return@coroutineScope
                                    wallet.credentialStatusSnapshots().collect(::installCredentialStatuses)
                                }
                                _state.update { if (it.credentialStatuses.readState == WalletDemoStatusReadState.Loading)
                                    it.copy(credentialStatuses = it.credentialStatuses.copy(readState = WalletDemoStatusReadState.Unavailable)) else it }
                                break
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) {
                                _state.update { it.copy(credentialStatuses = it.credentialStatuses.copy(readState = WalletDemoStatusReadState.Unavailable),
                                    credentialStatusError = "Credential status is unavailable. Try checking again.") }
                            }
                            // Reattach the local reader after an error. The foreground owner cancels this loop.
                            delay(5.seconds)
                        }
                    }
                }
        }
        scope.launch(dispatcher) {
            combine(state, foregroundSession, externalStatusReview) { ui, foreground, externalReview ->
                foreground != null && !externalReview && ui.auth == WalletAuthState.Unlocked && ui.presentationReview == null && !ui.isBusy
            }
                .distinctUntilChanged().collect { available ->
                    if (available) showPendingCredentialStatusNotices()
                }
        }
        scope.launch(dispatcher) {
            combine(state, foregroundSession, externalStatusReview, reconciledStatusOwner, automaticStatusCheck) { ui, foreground, externalReview, reconciled, automatic ->
                val ready = ui.session as? WalletSessionState.Ready
                if (ready == null || automaticStatusCheckOwner(ui, foreground, externalReview, reconciled) == null ||
                    (supportsBackgroundStatusChecks && ui.credentialStatuses.readState != WalletDemoStatusReadState.Available) ||
                    ui.checkingCredentialStatuses) return@combine null
                val inventory = ready.credentials.mapTo(mutableSetOf()) { it.id }
                val due = if (inventory != automatic?.inventory) automatic?.at ?: statusNow()
                    else ui.credentialStatuses.nextRefreshAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
                        ?: return@combine null
                StatusCheckSchedule(maxOf(due, automatic?.at?.plus(30.seconds) ?: due), inventory)
            }.distinctUntilChanged().collectLatest { schedule ->
                if (schedule == null) return@collectLatest
                delay((schedule.at - statusNow()).coerceIn(Duration.ZERO, 3_600.seconds))
                checkCredentialStatuses(force = false)
            }
        }
        scope.launch(dispatcher) {
            state
                .map { ui ->
                    ui.statusBanner()
                        ?.takeIf { banner -> banner.kind == WalletStatusKind.Success && ui.isStatusVisible }
                        ?.key
                }
                .distinctUntilChanged()
                .collect { key ->
                    statusHideJob?.cancel()
                    if (key == null) return@collect
                    statusHideJob = launch {
                        delay(SuccessBannerAutoHide)
                        dismissStatus(key)
                    }
                }
        }
    }

    private val accessController = WalletAccessController(
        store = pinStore, biometrics = biometricAuthenticator, scope = scope, dispatcher = dispatcher,
        current = { _state.value.access },
        update = { transform -> getAndUpdateState { it.copy(access = transform(it.access)) }.access },
        beforeSetupSave = {
            signingProtectionStore.save(_state.value.selectedSigningProtection)
            walletProviderPreferences?.beginSetup()
        },
        onUnlocked = {
            showBiometricSigningWarningIfNeeded(foregroundSequence.takeIf { it > 0 })
            bootstrapIfNeeded()
        },
    )

    init {
        when {
            _state.value.session is WalletSessionState.Resetting -> resetWallet()
            skipPin -> bootstrapIfNeeded()
        }
    }

    fun updatePin(value: String) = accessController.updatePin(value)
    fun updatePinConfirmation(value: String) = accessController.updatePin(value, confirmation = true)
    fun editSetupPin() = accessController.back()
    fun clearPin() = accessController.clearPin()
    fun submitPin() = accessController.submitPin()

    suspend fun updateWalletProviderSession(bearerToken: String): Boolean = withContext(dispatcher) {
        walletProviderMutex.withLock {
            val current = _state.value
            val provider = current.walletProvider ?: return@withLock false
            if (current.auth != WalletAuthState.Unlocked || current.session !is WalletSessionState.Ready ||
                walletResetJob?.isActive == true) return@withLock false
            try {
                checkNotNull(walletProviderPreferences).saveSession(provider, bearerToken)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun editWalletProvider(choice: WalletDemoProviderChoice): Boolean = withContext(dispatcher) {
        walletProviderMutex.withLock {
            val current = _state.value
            if (current.auth != WalletAuthState.Unlocked || current.session !is WalletSessionState.IdentitySetup ||
                current.walletProviderSetup == null || current.identityBusy || walletResetJob?.isActive == true) return@withLock false
            val preferences = checkNotNull(walletProviderPreferences)
            try {
                preferences.edit(choice)
                _state.update { it.copy(walletProviderSetup = preferences.setup(preferences.load())) }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun repairWalletProvider(draft: WalletDemoProviderDraft): Boolean = withContext(dispatcher) {
        walletProviderMutex.withLock {
            val current = _state.value
            if (current.auth != WalletAuthState.Unlocked || current.session !is WalletSessionState.Ready ||
                current.walletProviderSetup == null || walletResetJob?.isActive == true) return@withLock false
            val preferences = checkNotNull(walletProviderPreferences)
            try {
                preferences.repair(draft.choice, draft.bearerToken)
                _state.update { it.copy(walletProviderSetup = null, walletProvider = preferences.providerFor(draft.choice)) }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    fun retryPinStorage() = accessController.retryStorage()
    fun unlockWithBiometrics(force: Boolean = false) = accessController.unlockWithBiometrics(force)
    fun retryBiometricSetup() = accessController.retryBiometricSetup()
    fun continueWithoutBiometrics() = accessController.continueWithoutBiometrics()
    fun startPinChange() = accessController.startPinChange()
    fun cancelPinChange() = accessController.cancelPinChange()
    fun setBiometricUnlockEnabled(enabled: Boolean) = accessController.setBiometricUnlock(enabled)
    fun isBiometricUnlockAvailable(): Boolean = _state.value.access.biometricAvailable
    fun isBiometricUnlockEnabled(): Boolean = _state.value.access.biometricEnabled
    fun refreshBiometricUnlockAvailability() = accessController.refreshBiometrics()

    fun handleApplicationForegrounded() {
        foregroundSession.update { it ?: Any() }
        refreshBiometricUnlockAvailability()
        foregroundSequence += 1
        refreshBiometricSigningAvailability(foregroundSequence)
        refreshDigitalCredentialRegistration()
        if (supportsBackgroundStatusChecks) invalidateBackgroundStatusSnapshot()
        else checkCredentialStatuses(force = false)
        if (_state.value.auth == WalletAuthState.Unlocked && _state.value.session is WalletSessionState.IdentitySetup) {
            refreshIdentityChoices()
        }
    }

    fun handleApplicationBackgrounded() {
        foregroundSession.value = null
        statusReviewOwner?.let(::cancelReviewStatusRefresh)
        credentialStatusRefreshJob?.cancel()
    }

    fun setExternalCredentialStatusReviewActive(active: Boolean) {
        externalStatusReview.value = active
    }

    fun invalidateBackgroundStatusSnapshot() {
        if (foregroundSession.value != null && _state.value.auth == WalletAuthState.Unlocked) {
            scope.launch(dispatcher) { wallet.invalidateCredentialStatusSnapshot() }
        }
    }

    fun setBackgroundStatusSchedulingAvailable(available: Boolean) {
        _state.update { it.copy(backgroundStatusSchedulingAvailable = available) }
    }

    fun setBackgroundCredentialStatusChecks(enabled: Boolean) {
        if (!supportsBackgroundStatusChecks || !_state.value.automaticCredentialStatusChecks ||
            _state.value.backgroundStatusChecks == null || (enabled && !_state.value.backgroundStatusSchedulingAvailable)) return
        changeBackgroundStatus {
            val preference = if (enabled) DemoBackgroundStatusPreference.ENABLED else DemoBackgroundStatusPreference.OFF
            publishBackgroundStatus(wallet.setBackgroundStatusPreference(preference))
        }
    }

    private fun changeBackgroundStatus(update: suspend () -> Unit) {
        while (true) {
            val current = _state.value
            if (current.savingBackgroundStatus || current.auth != WalletAuthState.Unlocked ||
                current.session !is WalletSessionState.Ready || walletResetJob?.isActive == true) return
            if (_state.compareAndSet(current, current.copy(savingBackgroundStatus = true, backgroundStatusSaveFailed = false))) break
        }
        scope.launch(dispatcher) {
            try {
                backgroundStatusMutex.withLock {
                    if (walletResetJob?.isActive != true && !_state.value.isChangingSigningProtection &&
                        _state.value.auth == WalletAuthState.Unlocked && _state.value.session is WalletSessionState.Ready) update()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(backgroundStatusSaveFailed = true) }
            } finally {
                _state.update { it.copy(savingBackgroundStatus = false) }
            }
        }
    }

    private fun statusObservationOwner(
        ui: WalletDemoUiState = state.value,
        foreground: Any? = foregroundSession.value,
    ): StatusObservationOwner? =
        if (foreground != null && ui.auth == WalletAuthState.Unlocked && ui.session is WalletSessionState.Ready &&
            !ui.isChangingSigningProtection) {
            StatusObservationOwner(foreground, ui.credentialStatusContext)
        } else null

    private fun automaticStatusCheckOwner(
        ui: WalletDemoUiState,
        foreground: Any? = foregroundSession.value,
        externalReview: Boolean = externalStatusReview.value,
        reconciled: StatusObservationOwner? = reconciledStatusOwner.value,
    ): StatusObservationOwner? = statusObservationOwner(ui, foreground)?.takeIf { owner ->
        ui.automaticCredentialStatusChecks && (!supportsBackgroundStatusChecks || reconciled == owner) &&
            !externalReview && ui.selectedTab == WalletDemoTab.Credentials && ui.externalFlow == null &&
            ui.presentationReview == null && !ui.isBusy && !ui.credentialStatuses.legacySubmission
    }

    private suspend fun reconcileBackgroundStatusEnrollment(owner: StatusObservationOwner) {
        try {
            backgroundStatusMutex.withLock {
                val current = _state.value
                if (statusObservationOwner(current) != owner || walletResetJob?.isActive == true) return@withLock
                val enrollment = wallet.reconcileBackgroundStatus(current.automaticCredentialStatusChecks)
                currentCoroutineContext().ensureActive()
                if (statusObservationOwner() != owner) return@withLock
                if (current.automaticCredentialStatusChecks && enrollment?.preference == DemoBackgroundStatusPreference.PAUSED) {
                    applyAutomaticCredentialStatusChecks(false)
                }
                reconciledStatusOwner.value = owner
                publishBackgroundStatus(enrollment)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            _state.update { it.copy(backgroundStatusSaveFailed = true) }
        }
    }

    private suspend fun publishBackgroundStatus(enrollment: DemoBackgroundStatusEnrollment?) {
        reconcileBackgroundStatusSchedule?.invoke(enrollment?.binding)
        _state.update { it.copy(backgroundStatusChecks = enrollment?.let { it.preference != DemoBackgroundStatusPreference.OFF }) }
    }

    private suspend fun withStatusRefresh(owner: StatusObservationOwner, refresh: suspend () -> Unit) {
        val job = currentCoroutineContext().job
        statusRefreshJobs.update { it + job }
        try {
            // Register before checking the owner so deletion either sees this job or prevents the read.
            if (statusObservationOwner() != owner) throw CancellationException("Wallet changed before refresh")
            refresh()
        } finally {
            statusRefreshJobs.update { it - job }
        }
    }

    private suspend fun deleteWalletAndReconcileBackground() {
        // Reset and reprovision have closed admission. Disposed screens may still be releasing SDK handles.
        val pending = statusRefreshJobs.value
        pending.forEach { it.cancel() }
        pending.forEach { it.join() }
        backgroundStatusMutex.withLock {
            statusReaderMutex.withLock { wallet.deleteWallet() }
            clearStatusNotification()
            if (supportsBackgroundStatusChecks) {
                try {
                    publishBackgroundStatus(null)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The SDK has already retired the grant. A delivered worker will reconcile it.
                    _state.update { it.copy(backgroundStatusChecks = null, backgroundStatusSaveFailed = true) }
                }
            }
        }
    }

    fun setAutomaticCredentialStatusChecks(enabled: Boolean) {
        if (supportsBackgroundStatusChecks) {
            changeBackgroundStatus {
                val owner = statusObservationOwner()
                reconciledStatusOwner.value = null
                if (enabled) applyAutomaticCredentialStatusChecks(true)
                val enrollment = wallet.reconcileBackgroundStatus(automaticChecks = enabled, resumePaused = enabled)
                if (!enabled) applyAutomaticCredentialStatusChecks(false)
                reconciledStatusOwner.value = owner
                if (enabled) checkCredentialStatuses(force = false)
                publishBackgroundStatus(enrollment)
            }
        } else {
            try {
                applyAutomaticCredentialStatusChecks(enabled)
            } catch (_: Exception) {
                _state.update { it.copy(credentialStatusError = "Could not save the credential status preference.") }
            }
        }
    }

    private fun applyAutomaticCredentialStatusChecks(enabled: Boolean) {
        sharingSettings.setAutomaticCredentialStatusChecks(enabled)
        _state.update { it.copy(automaticCredentialStatusChecks = enabled, credentialStatusError = null) }
        if (!enabled) automaticStatusRefreshJob?.cancel()
        else if (!supportsBackgroundStatusChecks) checkCredentialStatuses(force = false)
    }

    fun dismissCredentialStatusNotice(message: String) {
        _state.update { current ->
            if (current.credentialStatusNotice == message) current.copy(credentialStatusNotice = null) else current
        }
    }

    fun handleCredentialStatusNotification() {
        _state.update { it.copy(statusNotificationOpened = true) }
        invalidateBackgroundStatusSnapshot()
    }

    fun credentialStatusNotificationOpenedOnHome() {
        _state.update { it.copy(statusNotificationOpened = false) }
    }

    fun acknowledgeCredentialStatusNotice(notice: WalletDemoCredentialStatusNotice) {
        val generation = loadingGeneration.value
        scope.launch(dispatcher) {
            if (loadingGeneration.value != generation || state.value.auth != WalletAuthState.Unlocked) return@launch
            try {
                wallet.acknowledgeCredentialStatusNotice(notice.credentialId, notice.version)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(credentialStatusError = "Could not dismiss the credential status notice.") }
            }
        }
    }

    /** The visible Details screen owns this check, including the wait for enrollment recovery. */
    suspend fun checkCredentialStatusWhileViewingDetails(credentialId: String) = whileViewing {
        combine(state, foregroundSession, externalStatusReview, reconciledStatusOwner, ::automaticStatusCheckOwner)
            .distinctUntilChanged()
            .collectLatest { owner ->
                if (owner == null || owner != automaticStatusCheckOwner(state.value)) return@collectLatest
                try {
                    withStatusRefresh(owner) {
                        wallet.refreshCredentialStatuses(setOf(credentialId), force = false)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Details retains the local observation and offers manual retry. */ }
            }
    }

    fun checkCredentialStatuses(ids: Set<String>? = null, force: Boolean = true) {
        startCredentialStatusRefresh(ids, force)
    }

    /** Explicit online review action; provider and offline hosts do not receive this capability. */
    fun checkPresentationCredentialStatus(credentialId: String, handle: WalletDemoPresentationPreviewHandle, navigationKey: Int) {
        val current = _state.value
        val owner = StatusReviewOwner(handle, navigationKey)
        if (!owner.matches(current) || !current.presentationReviewEnabled ||
            current.presentationPreview?.credentialOptions?.none { it.credentialId == credentialId } != false) return
        startCredentialStatusRefresh(setOf(credentialId), force = true, reviewOwner = owner)
    }

    fun presentationStatusRefreshRendered(id: Long) {
        _state.update { current ->
            if (current.presentationStatusRefresh?.let { it.id == id && it.phase == WalletDemoReviewStatusRefresh.Phase.AwaitingRender } == true)
                current.copy(presentationStatusRefresh = null) else current
        }
        if (_state.value.presentationStatusRefresh == null) statusReviewOwner = null
    }

    fun releasePresentationStatusRefresh(handle: WalletDemoPresentationPreviewHandle, navigationKey: Int) {
        cancelReviewStatusRefresh(StatusReviewOwner(handle, navigationKey))
    }

    private fun cancelReviewStatusRefresh(owner: StatusReviewOwner) {
        if (statusReviewOwner != owner) return
        statusReviewOwner = null
        credentialStatusRefreshToken = null
        credentialStatusRefreshJob?.cancel()
        credentialStatusRefreshJob = null
        _state.update { it.copy(presentationStatusRefresh = null, checkingCredentialStatuses = false) }
    }

    private fun startCredentialStatusRefresh(ids: Set<String>?, force: Boolean, reviewOwner: StatusReviewOwner? = null) {
        val token = Any()
        val sequence = ++credentialStatusRefreshSequence
        val settingsBatch = force && ids == null
        val reviewRefresh = reviewOwner?.let { WalletDemoReviewStatusRefresh(sequence, requireNotNull(ids).single(), WalletDemoReviewStatusRefresh.Phase.Checking) }
        var current = _state.value
        val owner = statusObservationOwner(current) ?: return
        while (true) {
            if (statusObservationOwner(current) != owner || current.session !is WalletSessionState.Ready ||
                current.checkingCredentialStatuses || current.presentationStatusRefresh != null || credentialStatusRefreshJob?.isActive == true) return
            if (reviewOwner != null && !reviewOwner.matches(current)) return
            if (!force && automaticStatusCheckOwner(current) == null) return
            if (_state.compareAndSet(current, current.copy(checkingCredentialStatuses = true, presentationStatusRefresh = reviewRefresh,
                credentialStatusSummary = if (settingsBatch) null else current.credentialStatusSummary,
                credentialStatusBatchError = if (settingsBatch) null else current.credentialStatusBatchError,
                credentialStatusError = null))) break
            current = _state.value
        }
        val generation = current.credentialStatusContext
        credentialStatusRefreshToken = token
        statusReviewOwner = reviewOwner
        if (!force) {
            automaticStatusCheck.value = AutomaticStatusCheck(statusNow(),
                current.session.credentials.mapTo(mutableSetOf()) { it.id })
        }
        val refreshJob = scope.launch(dispatcher) {
            var cancelled = false
            fun currentRequest(): Boolean = loadingGeneration.value == generation && credentialStatusRefreshToken === token &&
                (reviewOwner == null || reviewOwner.matches(_state.value))
            try {
                if (!currentRequest()) throw CancellationException("The credential status owner changed")
                if (!force && automaticStatusCheckOwner(_state.value) == null) return@launch
                withStatusRefresh(owner) {
                    val summary = wallet.refreshCredentialStatuses(ids, force)
                    currentCoroutineContext().ensureActive()
                    val snapshot = wallet.credentialStatusSnapshot()
                    currentCoroutineContext().ensureActive()
                    if (currentRequest()) {
                        installCredentialStatuses(snapshot)
                        _state.update { it.copy(credentialStatusSummary = if (settingsBatch) summary else it.credentialStatusSummary) }
                    }
                }
            } catch (cause: CancellationException) { cancelled = true; throw cause }
            catch (_: Exception) {
                if (currentRequest() && (force || !_state.value.credentialStatuses.legacySubmission)) _state.update { it.copy(
                    credentialStatusError = "Could not check credential status. Previous results are retained.",
                    credentialStatusBatchError = if (settingsBatch) "Could not check statuses. Try again." else it.credentialStatusBatchError) }
            }
            finally {
                if (loadingGeneration.value == generation && credentialStatusRefreshToken === token) {
                    val awaitingRender = reviewRefresh?.takeIf { !cancelled && reviewOwner.matches(_state.value) }
                        ?.copy(phase = WalletDemoReviewStatusRefresh.Phase.AwaitingRender)
                    _state.update { it.copy(checkingCredentialStatuses = false, presentationStatusRefresh = awaitingRender) }
                    if (awaitingRender == null) statusReviewOwner = null
                }
            }
        }
        credentialStatusRefreshJob = refreshJob
        if (!force) automaticStatusRefreshJob = refreshJob
    }

    private fun installCredentialStatuses(snapshot: WalletDemoCredentialStatuses) {
        presentation.statusSnapshotChanged(snapshot)
        if (snapshot.pendingNotices != null) {
            _state.update { it.copy(credentialStatuses = snapshot, credentialStatusNotice = null,
                credentialStatusError = if (!it.credentialStatuses.available) null else it.credentialStatusError) }
            if (snapshot.pendingNotices.isEmpty() && foregroundSession.value != null && state.value.auth == WalletAuthState.Unlocked) {
                clearStatusNotification()
            }
            return
        }
        val previous = _state.value.credentialStatuses.credentials
        announcedCredentialStatuses.keys.removeAll { snapshot.credentials[it]?.adverse != true }
        pendingCredentialStatusNotices.removeAll { snapshot.credentials[it]?.adverse != true }
        val changed = snapshot.credentials.filter { (id, status) ->
            status.adverse && previous[id] != null && previous[id]?.issue != status.issue &&
                announcedCredentialStatuses[id] != status.issue
        }
        changed.forEach { (id, status) -> announcedCredentialStatuses[id] = status.issue }
        pendingCredentialStatusNotices += changed.keys
        _state.update { it.copy(credentialStatuses = snapshot,
            credentialStatusError = if (!it.credentialStatuses.available) null else it.credentialStatusError) }
        showPendingCredentialStatusNotices()
    }

    private fun showPendingCredentialStatusNotices() {
        val current = _state.value
        val ready = current.session as? WalletSessionState.Ready ?: return
        if (foregroundSession.value == null || externalStatusReview.value || current.auth != WalletAuthState.Unlocked ||
            current.presentationReview != null || current.isBusy || pendingCredentialStatusNotices.isEmpty()) return
        val names = pendingCredentialStatusNotices.sorted().map { id ->
            ready.credentials.firstOrNull { it.id == id }?.toCardDisplayData()?.title ?: "Credential"
        }
        pendingCredentialStatusNotices.clear()
        _state.update { it.copy(credentialStatusNotice = "Status changed: ${names.joinToString(", ")}. Open the marked cards for details.") }
    }

    fun dismissSigningProtectionWarning() {
        _state.update { it.copy(signingProtectionWarning = null) }
    }

    fun setShowDcApiPresentationPreview(enabled: Boolean) = saveSharingPreference(
        "Could not save the wallet review preference. Try again.",
        { sharingSettings.setShowDcApiPresentationPreview(enabled) },
        { it.copy(showDcApiPresentationPreview = enabled) },
    )

    fun setProximityTransportProfile(profile: WalletDemoProximityTransportProfile) = saveSharingPreference(
        "Could not save the connection method. Try again.",
        { sharingSettings.setProximityTransportProfile(profile) },
        { it.copy(proximityTransportProfile = profile) },
    )

    fun setProximityApprovalMode(mode: WalletDemoProximityApprovalMode) = saveSharingPreference(
        "Could not save sharing approval. Try again.",
        { sharingSettings.setProximityApprovalMode(mode) },
        { it.copy(proximityApprovalMode = mode) },
    )

    private fun saveSharingPreference(message: String, persist: () -> Unit, update: (WalletDemoUiState) -> WalletDemoUiState) {
        try {
            persist()
            _state.update { update(it).copy(sharingSettingsError = null) }
        } catch (cause: CancellationException) { throw cause }
        catch (_: Exception) { _state.update { it.copy(sharingSettingsError = message) } }
    }

    fun selectSigningProtection(protection: WalletDemoSigningProtection) {
        if (signingProtectionMode != WalletDemoSigningProtectionMode.Optional) return
        _state.update { state ->
            if (state.auth !is WalletAuthState.Setup ||
                state.isAuthenticating ||
                (protection.requiresBiometrics &&
                    state.biometricSigningAvailability != WalletDemoSigningProtectionAvailability.Available)
            ) {
                state
            } else {
                state.copy(
                    selectedSigningProtection = protection,
                    signingProtectionError = null,
                )
            }
        }
    }

    fun requestSigningProtectionChange(protection: WalletDemoSigningProtection) {
        val current = _state.value
        if (!signingProtectionMode.allows(protection) || current.isBusy) return
        if (current.signingProtectionReprovisionTarget != null) {
            reprovisionWallet(
                target = protection,
                previousSelection = current.selectedSigningProtection,
                recovering = true,
            )
            return
        }
        val applied = (current.session as? WalletSessionState.Ready)?.signingProtection
        if (applied == protection) return
        val previousSelection = current.selectedSigningProtection

        _state.update {
            it.copy(
                selectedSigningProtection = protection,
                isChangingSigningProtection = true,
                pendingSigningProtectionChange = null,
                signingProtectionError = null,
            )
        }
        scope.launch(dispatcher) {
            runCatching { wallet.signingProtectionAvailability(protection) }
                .onSuccess { availability ->
                    if (availability != WalletDemoSigningProtectionAvailability.Available) {
                        _state.update {
                            it.copy(
                                isChangingSigningProtection = false,
                                selectedSigningProtection = previousSelection,
                                signingProtectionError = availability.displayMessage(),
                            )
                        }
                    } else if (_state.value.session is WalletSessionState.Ready) {
                        _state.update {
                            it.copy(
                                isChangingSigningProtection = false,
                                pendingSigningProtectionChange = protection,
                            )
                        }
                    } else {
                        runCatching { signingProtectionStore.save(protection) }
                            .onSuccess {
                                _state.update {
                                    it.copy(
                                        selectedSigningProtection = protection,
                                        isChangingSigningProtection = false,
                                        signingProtectionError = null,
                                    )
                                }
                                bootstrapIfNeeded()
                            }
                            .onFailure { error -> setSigningProtectionError(error, previousSelection) }
                    }
                }
                .onFailure { error -> setSigningProtectionError(error, previousSelection) }
        }
    }

    fun cancelSigningProtectionChange() {
        _state.update {
            it.copy(
                selectedSigningProtection =
                    (it.session as? WalletSessionState.Ready)?.signingProtection
                        ?: signingProtectionMode.resolve(signingProtectionStore.load()),
                pendingSigningProtectionChange = null,
                signingProtectionError = null,
            )
        }
    }

    fun confirmSigningProtectionChange() {
        val current = _state.value
        val target = current.pendingSigningProtectionChange ?: return
        if (current.isBusy) return
        val previousSelection = (current.session as? WalletSessionState.Ready)?.signingProtection
            ?: signingProtectionMode.resolve(signingProtectionStore.load())
        reprovisionWallet(target, previousSelection, recovering = false)
    }

    private fun reprovisionWallet(
        target: WalletDemoSigningProtection,
        previousSelection: WalletDemoSigningProtection,
        recovering: Boolean,
    ) {
        _state.update {
            it.copy(
                isChangingSigningProtection = true,
                pendingSigningProtectionChange = null,
                signingProtectionError = null,
            )
        }
        scope.launch(dispatcher) {
            var replacementStarted = recovering
            runCatching {
                val availability = wallet.signingProtectionAvailability(target)
                check(availability == WalletDemoSigningProtectionAvailability.Available) {
                    availability.displayMessage().orEmpty()
                }
                signingProtectionStore.save(target)
                cancelActiveWalletWork()
                cancelLoading().join()
                replacementStarted = true
                deleteWalletAndReconcileBackground()
                val result = wallet.bootstrap(target)
                if (result.signingProtection != target) {
                    throw WalletDemoKeyOperationException("Reprovisioned wallet did not apply the selected signing protection")
                }
                val credentials = wallet.listCredentialSummaries()
                result to credentials
            }.onSuccess { (result, credentials) ->
                statusHideJob?.cancel()
                _state.update { state ->
                    state.walletReplacementState(
                        session = WalletSessionState.Ready(
                            did = result.did,
                            keyId = result.keyId,
                            publicJwk = result.publicJwk,
                            signingProtection = result.signingProtection,
                            credentials = credentials,
                        ),
                        selectedSigningProtection = target,
                    ).copy(warning = result.warning)
                }
                refreshDigitalCredentialRegistration()
            }.onFailure { error ->
                if (!replacementStarted) {
                    runCatching { signingProtectionStore.save(previousSelection) }
                }
                _state.update { state ->
                    val message = WalletDisplayText.failure(
                        WalletDisplayText.SigningProtectionChangeFailed,
                        error,
                    )
                    if (replacementStarted) {
                        state.walletReplacementState(
                            session = WalletSessionState.Failed(message),
                            selectedSigningProtection = target,
                            signingProtectionReprovisionTarget = target,
                        ).copy(signingProtectionError = message)
                    } else {
                        state.copy(
                            selectedSigningProtection = previousSelection,
                            pendingSigningProtectionChange = null,
                            isChangingSigningProtection = false,
                            signingProtectionError = message,
                        )
                    }
                }
            }
        }
    }

    fun lock() {
        if (skipPin) return
        cancelLoading()
        accessController.cancelAttempt()
        receiveJob?.cancel()
        presentation.cancelWork()
        val previous = getAndUpdateState {
            it.copy(
                access = it.access.copy(auth = WalletAuthState.Login(), operation = WalletAccessOperation.Idle,
                    pinChange = null, settingsNotice = null),
                session = if (it.session is WalletSessionState.Bootstrapping) WalletSessionState.NotBootstrapped else it.session,
                externalFlow = null,
                selectedTab = WalletDemoTab.Credentials,
                operation = WalletOperationState.Idle,
                requestDrafts = it.requestDrafts.copy(txCode = ""),
                offerPreview = null,
                receiveNavigationResetKey = it.receiveNavigationResetKey + 1,
                presentationReview = null,
                paymentReview = WalletDemoPaymentReview.NotRequired,
                claimReview = WalletDemoClaimReview.Legacy,
                selectedPresentationCredentialOptions = emptySet(),
                selectedPresentationDisclosureOptions = emptySet(),
                presentationCompleted = false,
                pendingPresentationContinuation = null,
                presentationNavigationResetKey = it.presentationNavigationResetKey + 1,
            )
        }
        if (issuanceSession.value is ActiveIssuance.AwaitingBrowserReturn) issuanceSession.value = null else cancelIssuance()
        discardPresentationPreview(previous.activePresentationPreviewHandle())
    }

    fun dismissStatus(key: String? = _state.value.statusBanner()?.key) {
        val dismissedKey = key ?: return
        _state.update { state ->
            if (state.statusBanner()?.key != dismissedKey) {
                state
            } else {
                state.copy(statusDismissedKey = dismissedKey, statusExpanded = false)
            }
        }
    }

    fun toggleStatusExpanded() {
        _state.update { state ->
            if (state.statusBanner()?.kind != WalletStatusKind.Error || !state.isStatusVisible) {
                state
            } else {
                state.copy(statusExpanded = !state.statusExpanded)
            }
        }
    }

    suspend fun credentialDetails(id: String): WalletDemoCredential? = whileViewing { wallet.credential(id) }

    // A detail read belongs to both the visible screen and the wallet that must drain it before close.
    private suspend fun <T> whileViewing(read: suspend () -> T): T {
        val operation = scope.async(dispatcher) { read() }
        return try {
            operation.await()
        } finally {
            operation.cancel()
        }
    }

    fun deleteCredential(credentialId: String) {
        if (_state.value.session !is WalletSessionState.Ready) return
        scope.launch(dispatcher) {
            runCatching { wallet.deleteCredential(credentialId) }
                .onSuccess { removed ->
                    if (!removed) return@onSuccess
                    runCatching { wallet.listCredentialSummaries() }
                        .onSuccess { credentials ->
                            val previous = getAndUpdateState { state ->
                                if (state.session !is WalletSessionState.Ready) return@getAndUpdateState state
                                val hadReview = state.presentationReview != null
                                state.copy(
                                    session = state.sessionWithCredentials(credentials),
                                    presentationReview = null,
                                    paymentReview = WalletDemoPaymentReview.NotRequired,
                                    claimReview = WalletDemoClaimReview.Legacy,
                                    selectedPresentationCredentialOptions = emptySet(),
                                    selectedPresentationDisclosureOptions = emptySet(),
                                    presentationCompleted = false,
                                    presentationNavigationResetKey =
                                        if (hadReview) state.presentationNavigationResetKey + 1 else state.presentationNavigationResetKey,
                                )
                            }
                            if (previous.presentationReview != null) {
                                discardPresentationPreview(previous.activePresentationPreviewHandle())
                            }
                        }
                }
                .onFailure { error ->
                    setOperationError(WalletDisplayText.DeleteCredentialFailed, error, _state.value.selectedTab)
                }
        }
    }

    fun resetWallet(beforeDelete: suspend () -> Unit = {}) {
        if (walletResetJob?.isActive == true) return
        accessController.cancelAttempt()
        cancelActiveWalletWork()
        val loadingStopped = cancelLoading()
        walletResetJob = scope.launch(dispatcher) {
            loadingStopped.join()
            try {
                beforeDelete()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                setOperationError(WalletDisplayText.ResetWalletFailed, error, _state.value.selectedTab)
                return@launch
            }
            val previous = getAndUpdateState {
                WalletDemoUiState(
                    access = it.access, session = WalletSessionState.Resetting(),
                    backgroundStatusSchedulingAvailable = it.backgroundStatusSchedulingAvailable,
                )
            }
            try {
                val restore = walletProviderMutex.withLock { walletProviderPreferences?.beginReset() }
                try {
                    deleteWalletAndReconcileBackground()
                } catch (busy: DemoWalletStorageInUse) {
                    if (previous.session is WalletSessionState.Resetting) throw busy
                    walletProviderMutex.withLock { restore?.invoke() }
                    // Keep the wallet, but never reopen a review cancelled before deletion.
                    val usable = previous.walletReplacementState(previous.session, previous.selectedSigningProtection)
                    _state.update { usable.copy(access = it.access, deferredCredentials = previous.deferredCredentials) }
                    setOperationError(WalletDisplayText.ResetWalletFailed, busy, previous.selectedTab)
                    return@launch
                }
                walletProviderMutex.withLock {
                    if (walletProviderPreferences == null) pinStore.clear()
                    else walletProviderPreferences.finishReset {
                        pinStore.clear()
                        check(!pinStore.hasPin()) { "Could not remove the wallet PIN." }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = WalletDisplayText.failure(WalletDisplayText.ResetWalletFailed, error)
                _state.update { it.copy(session = WalletSessionState.Resetting(message)) }
                return@launch
            }
            statusHideJob?.cancel()
            val schedulingAvailable = _state.value.backgroundStatusSchedulingAvailable
            _state.value = initialState().copy(
                credentialStatusContext = loadingGeneration.value, backgroundStatusSchedulingAvailable = schedulingAvailable,
            )
            refreshBiometricSigningAvailability()
            walletResetJob = null
            if (skipPin) bootstrapIfNeeded()
        }
    }

    fun selectTab(tab: WalletDemoTab) {
        _state.update { it.copy(selectedTab = tab) }
    }

    private fun WalletDemoUiState.sessionWithCredentials(credentials: List<WalletDemoCredential>): WalletSessionState {
        val ready = session as? WalletSessionState.Ready ?: return session
        return ready.copy(credentials = credentials, credentialRevision = ready.credentialRevision + 1)
    }

    /**
     * Reloads credentials from the store into the ready session.
     *
     * Needed after a CREATE_CREDENTIAL provider activity (or another process-local wallet handle)
     * writes credentials while this controller's in-memory list is still stale.
     * Keep only the latest notification until the same unlocked wallet is idle.
     */
    fun refreshCredentialsFromStore() {
        val owner = _state.value
        if (owner.auth != WalletAuthState.Unlocked || owner.session !is WalletSessionState.Ready) return

        fun sameWallet(state: WalletDemoUiState) =
            state.auth == WalletAuthState.Unlocked && state.credentialStatusContext == owner.credentialStatusContext &&
                state.session is WalletSessionState.Ready && state.session.keyId == owner.session.keyId &&
                state.session.did == owner.session.did

        storeRefreshJob?.cancel()
        storeRefreshJob = scope.launch(dispatcher) {
            try {
                while (true) {
                    val current = _state.first { !it.isBusy || !sameWallet(it) }
                    if (!sameWallet(current)) return@launch
                    val refreshed = readLocalIssuance(current)
                    currentCoroutineContext().ensureActive()

                    // A concurrent operation may have changed the receipt or preview during the read.
                    // Re-read against the new state instead of applying stale evidence.
                    fun canApply(state: WalletDemoUiState) = sameWallet(state) && !state.isBusy &&
                        state.session === current.session && state.receiveNavigationResetKey == current.receiveNavigationResetKey &&
                        state.issuanceReceipt === current.issuanceReceipt && state.offerPreview === current.offerPreview

                    val previous = getAndUpdateState { if (canApply(it)) it.withLocalIssuance(refreshed) else it }
                    if (canApply(previous)) return@launch
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed observation leaves the previous inventory and recovery choices intact.
            }
        }
    }

    fun completePresentationContinuation() {
        _state.update { state ->
            val pending = state.pendingPresentationContinuation ?: return@update state
            state.withPublishedStatus().copy(
                operation = WalletOperationState.Succeeded(
                    message = pending.successMessage,
                    tab = WalletDemoTab.Present,
                ),
                presentationCompleted = true,
                requestDrafts = state.requestDrafts.copy(presentationRequestUrl = ""),
                pendingPresentationContinuation = null,
            )
        }
    }

    fun failPresentationContinuation(reason: String) {
        _state.update { state ->
            if (state.pendingPresentationContinuation == null) return@update state
            state.withPublishedStatus().copy(
                operation = WalletOperationState.Failed(
                    message = WalletDisplayText.failure(WalletDisplayText.PresentationContinuationFailed, reason),
                    tab = WalletDemoTab.Present,
                ),
                presentationCompleted = true,
                pendingPresentationContinuation = null,
            )
        }
    }

    fun updateOfferUrl(value: String) {
        receiveJob?.cancel()
        cancelIssuance()
        getAndUpdateState {
            it.copy(
                requestDrafts = it.requestDrafts.copy(
                    offerUrl = value,
                    txCode = "",
                ),
                offerPreview = null,
                lastReceivedCredentialIds = emptyList(),
                issuanceReceipt = null,
                receiveCompleted = false,
                operation = WalletOperationState.Idle,
            )
        }
    }

    fun updateTxCode(value: String) {
        if (_state.value.offerPreview?.awaitingSigning == true) return
        _state.update {
            val normalized = it.offerPreview?.transactionCode?.normalizeInput(value) ?: value
            it.copy(requestDrafts = it.requestDrafts.copy(txCode = normalized))
        }
    }

    fun updatePresentationRequestUrl(value: String) {
        presentation.cancelWork()
        val previous = getAndUpdateState {
            it.copy(
                requestDrafts = it.requestDrafts.copy(presentationRequestUrl = value),
                presentationReview = null,
                paymentReview = WalletDemoPaymentReview.NotRequired,
                claimReview = WalletDemoClaimReview.Legacy,
                selectedPresentationCredentialOptions = emptySet(),
                selectedPresentationDisclosureOptions = emptySet(),
                presentationCompleted = false,
                pendingPresentationContinuation = null,
                presentationNavigationResetKey = it.presentationNavigationResetKey + 1,
                operation = if (
                    it.operation == WalletOperationState.ResolvingPresentation ||
                    it.operation == WalletOperationState.Presenting ||
                    it.operation == WalletOperationState.DecliningPresentation
                ) {
                    WalletOperationState.Idle
                } else {
                    it.operation
                },
            )
        }
        discardPresentationPreview(previous.activePresentationPreviewHandle())
    }

    fun handleDeepLink(url: String) {
        when (WalletDeepLinkScheme.parse(url)) {
            WalletDeepLinkScheme.CredentialOffer -> openResolvedLink(url, WalletLinkKind.Offer)
            WalletDeepLinkScheme.PresentationRequest -> openResolvedLink(url, WalletLinkKind.Presentation)
            WalletDeepLinkScheme.AuthorizationCallback -> continueAuthorization(url)
            null -> Unit
        }
    }

    /** Scanner and external links share one pending request, including resolved HTTPS links. */
    fun openResolvedLink(url: String, kind: WalletLinkKind) {
        if (kind == WalletLinkKind.AuthorizationCallback) {
            continueAuthorization(url)
            return
        }
        val flowKind = when (kind) {
            WalletLinkKind.Offer -> WalletExternalFlow.Kind.Offer
            WalletLinkKind.Presentation -> WalletExternalFlow.Kind.Presentation
            else -> return
        }
        val current = _state.value
        if (current.externalFlow?.url == url) return
        if (current.offerPreview?.awaitingSigning == true || !current.canAcceptExternalRequest || !canOpenExternalRequest()) {
            _state.update { it.copy(incomingLinkNotice = "Finish the current operation before opening another link.") }
            return
        }
        receiveJob?.cancel()
        cancelIssuance()
        presentation.cancelWork()
        val previous = getAndUpdateState {
            it.copy(
                selectedTab = if (flowKind == WalletExternalFlow.Kind.Offer) WalletDemoTab.Receive else WalletDemoTab.Present,
                externalFlow = WalletExternalFlow.Pending(url, flowKind),
                requestDrafts = it.requestDrafts.copy(
                    offerUrl = if (flowKind == WalletExternalFlow.Kind.Offer) url else "",
                    presentationRequestUrl = if (flowKind == WalletExternalFlow.Kind.Presentation) url else "",
                    txCode = "",
                ),
                offerPreview = null,
                lastReceivedCredentialIds = emptyList(),
                issuanceReceipt = null,
                receiveCompleted = false,
                receiveNavigationResetKey = it.receiveNavigationResetKey + 1,
                presentationReview = null,
                paymentReview = WalletDemoPaymentReview.NotRequired,
                claimReview = WalletDemoClaimReview.Legacy,
                selectedPresentationCredentialOptions = emptySet(),
                selectedPresentationDisclosureOptions = emptySet(),
                presentationCompleted = false,
                pendingPresentationContinuation = null,
                presentationNavigationResetKey = it.presentationNavigationResetKey + 1,
                operation = WalletOperationState.Idle,
            )
        }
        discardPresentationPreview(previous.activePresentationPreviewHandle())
    }

    /** Called by the host after unlock/setup. Recomposition or Activity recreation cannot replay it. */
    fun prepareExternalFlow() {
        val current = _state.value
        val pending = current.externalFlow as? WalletExternalFlow.Pending ?: return
        if (current.auth != WalletAuthState.Unlocked || current.session !is WalletSessionState.Ready || current.isBusy) return
        if (!_state.compareAndSet(current, current.copy(externalFlow = WalletExternalFlow.Active(pending.url, pending.kind)))) return
        when (pending.kind) {
            WalletExternalFlow.Kind.Offer -> previewOffer()
            WalletExternalFlow.Kind.Presentation -> previewPresentation()
        }
    }

    fun closeExternalFlow(): Boolean {
        val current = _state.value
        if (current.externalFlow == null || !current.canDismissExternalFlow) return false
        if (current.offerPreview?.awaitingSigning == true) {
            declineOffer()
            return true
        }
        if (!_state.compareAndSet(current, current.copy(externalFlow = null, incomingLinkNotice = null))) return false
        startNewReceiveFlow()
        startNewPresentationFlow()
        selectTab(WalletDemoTab.Credentials)
        return true
    }

    fun dismissIncomingLinkNotice() { _state.update { it.copy(incomingLinkNotice = null) } }

    fun startNewReceiveFlow() {
        receiveJob?.cancel()
        cancelIssuance()
        getAndUpdateState {
            it.copy(
                requestDrafts = it.requestDrafts.copy(
                    offerUrl = "",
                    txCode = "",
                ),
                offerPreview = null,
                lastReceivedCredentialIds = emptyList(),
                issuanceReceipt = null,
                receiveCompleted = false,
                receiveNavigationResetKey = it.receiveNavigationResetKey + 1,
                operation = WalletOperationState.Idle,
            )
        }
    }

    fun startNewPresentationFlow() {
        presentation.cancelWork()
        val previous = getAndUpdateState {
            it.copy(
                requestDrafts = it.requestDrafts.copy(presentationRequestUrl = ""),
                presentationReview = null,
                paymentReview = WalletDemoPaymentReview.NotRequired,
                claimReview = WalletDemoClaimReview.Legacy,
                selectedPresentationCredentialOptions = emptySet(),
                selectedPresentationDisclosureOptions = emptySet(),
                presentationCompleted = false,
                pendingPresentationContinuation = null,
                presentationNavigationResetKey = it.presentationNavigationResetKey + 1,
                operation = WalletOperationState.Idle,
            )
        }
        discardPresentationPreview(previous.activePresentationPreviewHandle())
    }

    /** Installs a wallet-bound migration session in the usual receipt, browser and deferred UI. */
    fun reviewMigrationIssuance(session: WalletDemoIssuanceSession) {
        check(_state.value.auth == WalletAuthState.Unlocked && _state.value.session is WalletSessionState.Ready)
        if (issuanceSession.value?.session?.id == session.id) {
            _state.update { it.copy(selectedTab = WalletDemoTab.Receive) }
            return
        }
        startNewReceiveFlow()
        issuanceSession.value = ActiveIssuance.Reviewing(session)
        _state.update { it.copy(selectedTab = WalletDemoTab.Receive, offerPreview = session.preview,
            issuanceCopyCounts = initialIssuanceCopyCounts(session.preview), operation = WalletOperationState.OfferPreview) }
    }

    fun previewOffer() {
        val current = _state.value
        val offerUrl = current.requestDrafts.offerUrl.trim()
        if (!current.receiveActionEnabled || offerUrl.isBlank()) return
        val request = ReceiveRequest(offerUrl, current.receiveNavigationResetKey)
        if (!_state.compareAndSet(current, current.copy(operation = WalletOperationState.ResolvingOffer))) return

        receiveJob = scope.launch(dispatcher) {
            var startedSession: WalletDemoIssuanceSession? = null
            try {
                walletProviderPreferences?.checkIssuanceSetup()
                val session = wallet.startIssuance(
                    offerUrl = offerUrl,
                    redirectUri = issuanceRedirectUri,
                )
                startedSession = session
                currentCoroutineContext().ensureActive()
                val installed = updateIfCurrent(request, WalletOperationState.ResolvingOffer) {
                    it.copy(
                        offerPreview = session.preview,
                        issuanceCopyCounts = initialIssuanceCopyCounts(
                            session.preview,
                            batchSuggestion?.takeIf { hint -> hint.offerUrl == offerUrl }?.copies ?: 1,
                        ),
                        operation = WalletOperationState.OfferPreview,
                    )
                }
                if (installed) {
                    issuanceSession.value = ActiveIssuance.Reviewing(session)
                } else {
                    wallet.cancelIssuance(session.id)
                }
                startedSession = null
            } catch (cancellation: CancellationException) {
                startedSession?.let { session ->
                    withContext(NonCancellable) { runCatching { wallet.cancelIssuance(session.id) } }
                }
                throw cancellation
            } catch (error: Throwable) {
                startedSession?.let { session ->
                    withContext(NonCancellable) { runCatching { wallet.cancelIssuance(session.id) } }
                }
                updateIfCurrent(request, WalletOperationState.ResolvingOffer) {
                    it.withFailedOperation(
                        WalletDisplayText.failure(WalletDisplayText.ReceiveFailed, offerPreparationMessage(error)),
                        WalletDemoTab.Receive,
                    )
                }
            }
        }
    }

    fun updateIssuanceCopies(configurationId: String, copies: Int) {
        val current = _state.value
        val preview = current.offerPreview ?: return
        if (!current.offerReviewEnabled || preview.awaitingSigning || preview.selectionLocked || preview.offeredCredentials.none { it.configurationId == configurationId }) return
        val count = copies.coerceIn(0, issuanceCopyLimit(preview, current.issuanceCopyCounts, configurationId))
        _state.compareAndSet(current, current.copy(issuanceCopyCounts = current.issuanceCopyCounts + (configurationId to count)))
    }

    fun acceptOffer() {
        val current = _state.value
        val ready = current.session as? WalletSessionState.Ready ?: return
        if (!current.acceptOfferEnabled) return
        val preview = current.offerPreview ?: return
        val active = issuanceSession.value ?: return
        val session = active.session ?: return
        val offerUrl = current.requestDrafts.offerUrl.trim()
        // Only forward a tx_code when the offer actually requested one; issuers now reject
        // an unsolicited tx_code (OpenID4VCI 1.0 §6.3).
        val txCode = current.requestDrafts.txCode.trim().ifBlank { null }
            ?.takeIf { preview.transactionCode != null }
        val request = ReceiveRequest(offerUrl, current.receiveNavigationResetKey)
        if (!_state.compareAndSet(current, current.copy(operation = WalletOperationState.Receiving))) return

        receiveJob = scope.launch(dispatcher) {
            try {
                if (preview.awaitingSigning) {
                    completeIssuanceOutcome(ready, request, wallet.approveSigning(session.id), preview.signingReview)
                    return@launch
                }
                val selections = preview.credentialSelections(current.issuanceCopyCounts, WalletDemoHolderBinding(ready.keyId))
                when (session.grant) {
                    WalletDemoIssuanceGrant.PreAuthorizedCode -> {
                        val submitted = ActiveIssuance.Submitted(active.session)
                        if (!issuanceSession.compareAndSet(active, submitted)) return@launch
                        val outcome = try {
                            wallet.continuePreAuthorizedIssuance(session.id, txCode, selections)
                        } catch (error: ReviewedOfferReadFailure) {
                            issuanceSession.compareAndSet(submitted, active)
                            throw error
                        }
                        completeIssuanceOutcome(ready, request, outcome)
                    }
                    WalletDemoIssuanceGrant.AuthorizationCode -> {
                        val authorization = wallet.beginAuthorizationIssuance(session.id, session.registeredRedirectUri ?: issuanceRedirectUri, selections)
                        currentCoroutineContext().ensureActive()
                        val waiting = ActiveIssuance.AwaitingBrowserReturn(session, authorization.id)
                        if (!isCurrent(request) || !issuanceSession.compareAndSet(active, waiting)) return@launch
                        updateIfCurrent(request, WalletOperationState.Receiving) {
                            it.copy(authorizationRequestUrl = authorization.url, operation = WalletOperationState.OfferPreview)
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: ReviewedOfferUnavailable) {
                completeIssuanceOutcome(ready, request, error.outcome)
            } catch (error: Throwable) {
                val retained = issuanceSession.value
                if (!preview.awaitingSigning && retained?.session == session) {
                    val state = readIssuanceReviewState { wallet.issuanceReviewState(session.id) }
                    currentCoroutineContext().ensureActive()
                    val review = if (state == IssuanceReviewState.Unavailable) null
                        else preview.copy(selectionLocked = state != IssuanceReviewState.Editable)
                    if (!issuanceSession.compareAndSet(retained, review?.let { ActiveIssuance.Reviewing(session) })) return@launch
                    updateIfCurrent(request, WalletOperationState.Receiving) { it.copy(offerPreview = review) }
                    if (review == null) runCatching { wallet.cancelIssuance(session.id) }
                }
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.withFailedOperation(WalletDisplayText.failure(WalletDisplayText.ReceiveFailed, error), WalletDemoTab.Receive)
                }
            }
        }
    }

    fun declineOffer() {
        val sessionId = issuanceSession.value?.session?.id ?: return
        val current = _state.value
        if (current.offerPreview?.awaitingSigning == true) {
            if (!current.offerReviewEnabled) return
            val request = ReceiveRequest(current.requestDrafts.offerUrl.trim(), current.receiveNavigationResetKey)
            if (!_state.compareAndSet(current, current.copy(operation = WalletOperationState.Receiving))) return
            receiveJob = scope.launch(dispatcher) {
                val failure = try {
                    wallet.declineSigning(sessionId).signingDeclineError()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    error.message ?: "Could not decline signing."
                }
                currentCoroutineContext().ensureActive()
                if (!isCurrent(request) || issuanceSession.value?.session?.id != sessionId) return@launch
                if (failure == null) {
                    finishDecliningOffer()
                } else {
                    updateIfCurrent(request, WalletOperationState.Receiving) {
                        it.withFailedOperation(WalletDisplayText.failure(WalletDisplayText.ReceiveFailed, failure), WalletDemoTab.Receive)
                    }
                }
            }
            return
        }

        val declined = finishDecliningOffer()
        scope.launch(dispatcher) {
            try {
                wallet.cancelIssuance(sessionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update {
                    if (it.operation == declined) it.withFailedOperation(
                        WalletDisplayText.failure(WalletDisplayText.ReceiveFailed, error), WalletDemoTab.Credentials,
                    ) else it
                }
            }
        }
    }

    private fun finishDecliningOffer(): WalletOperationState.Succeeded {
        issuanceSession.value = null
        val declineTab = WalletDemoTab.Credentials
        val declined = WalletOperationState.Succeeded(WalletDisplayText.CredentialOfferDeclined, declineTab)
        _state.update {
            it.copy(
                offerPreview = null, authorizationRequestUrl = null,
                requestDrafts = it.requestDrafts.copy(offerUrl = "", txCode = ""),
                receiveCompleted = false,
                selectedTab = WalletDemoTab.Credentials,
                externalFlow = null,
                operation = declined,
                receiveNavigationResetKey = it.receiveNavigationResetKey + 1,
            ).withPublishedStatus()
        }
        return declined
    }

    private suspend fun completeIssuanceOutcome(
        ready: WalletSessionState.Ready,
        request: ReceiveRequest,
        rawOutcome: WalletDemoIssuanceOutcome,
        previousReview: WalletDemoIssuanceOutcome.Failed? = null,
    ) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(request)) return
        val active = issuanceSession.value ?: return
        val latest = readContinuations(rawOutcome, previousReview)
        val sessionId = active.session?.id ?: previousReview?.retry?.sessionId
        val evidence = deliveryEvidence(sessionId, previousReview?.deferredCredentials.orEmpty().map { it.id }.toSet(),
            wallet::deliveryResults)
        currentCoroutineContext().ensureActive()
        if (!isCurrent(request)) return
        val collected = evidence.completed
        if (collected.isNotEmpty()) {
            updateIfCurrent(request, WalletOperationState.Receiving) { state ->
                state.copy(deferredCredentials = state.deferredCredentials.filterNot { it.id in collected })
            }
        }
        val refreshed = rawOutcome.withContinuations(latest, signingReview = previousReview, evidence = evidence)
        val reviewed = _state.value
        val issuer = reviewed.offerPreview?.issuer
        val outcome = refreshed.withRevocationMessage(reviewed.offerPreview, reviewed.issuanceCopyCounts)
        val ids = when (outcome) {
            is WalletDemoIssuanceOutcome.Stored -> outcome.credentialIds
            is WalletDemoIssuanceOutcome.Deferred -> {
                issuanceSession.compareAndSet(active, null)
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.copy(
                        offerPreview = null,
                        authorizationRequestUrl = null,
                        deferredCredentials = (it.deferredCredentials + outcome.credentials)
                            .associateBy(WalletDemoDeferredCredential::id).values.toList(),
                        lastReceivedCredentialIds = outcome.storedCredentialIds,
                        issuanceReceipt = WalletDemoIssuanceReceipt(issuer, outcome.credentials.map { pending -> pending.id }.toSet(),
                            sessionId = sessionId ?: outcome.credentials.firstOrNull()?.sessionId),
                        receiveCompleted = false,
                    )
                }
                val credentials = readReceiptSummaries(outcome.storedCredentialIds, ready.credentials)
                currentCoroutineContext().ensureActive()
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.copy(
                        session = it.sessionWithCredentials(credentials),
                        operation = WalletOperationState.Succeeded(
                            requireNotNull(outcome.partialProgressSummary()),
                            WalletDemoTab.Receive,
                        ),
                    ).withPublishedStatus()
                }
                return
            }
            WalletDemoIssuanceOutcome.Cancelled -> {
                issuanceSession.compareAndSet(active, null)
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.copy(
                        offerPreview = null,
                        authorizationRequestUrl = null,
                        requestDrafts = it.requestDrafts.copy(offerUrl = "", txCode = ""),
                        lastReceivedCredentialIds = emptyList(),
                        issuanceReceipt = null,
                        receiveCompleted = false,
                        selectedTab = WalletDemoTab.Receive,
                        operation = WalletOperationState.Succeeded(
                            message = WalletDisplayText.CredentialOfferDeclined,
                            tab = WalletDemoTab.Receive,
                        ),
                        receiveNavigationResetKey = it.receiveNavigationResetKey + 1,
                    ).withPublishedStatus()
                }
                return
            }
            is WalletDemoIssuanceOutcome.Failed -> {
                val restored = if (active.session == null && outcome.retry != null) {
                    restoreIssuanceReview(request, active, outcome) ?: return
                } else null
                val signingReview = outcome.signingReviewAfter(previousReview, evidence)
                if (restored != null) {
                    val next = if (outcome.signing == null) ActiveIssuance.Reviewing(restored.session)
                        else ActiveIssuance.Submitted(restored.session)
                    if (!issuanceSession.compareAndSet(active, next)) return
                } else if (outcome.offerConsumed) issuanceSession.compareAndSet(active, null)
                else if (signingReview == null && outcome.deferredCredentials.isEmpty()) {
                    active.session?.let { issuanceSession.compareAndSet(active, ActiveIssuance.Reviewing(it)) }
                }
                val reviewId = (restored?.session ?: active.session)?.id
                val lockSelections = if (!outcome.offerConsumed && signingReview == null && reviewId != null) {
                    val state = readIssuanceReviewState { wallet.issuanceReviewState(reviewId) }
                    currentCoroutineContext().ensureActive()
                    state != IssuanceReviewState.Editable
                } else false
                val progress = signingReview ?: outcome
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.copy(
                        offerPreview = if (outcome.offerConsumed) null
                            else (it.offerPreview ?: restored?.session?.preview)?.copy(signingReview = signingReview, selectionLocked = lockSelections),
                        issuanceCopyCounts = restored?.copyCounts ?: it.issuanceCopyCounts,
                        authorizationRequestUrl = null,
                        requestDrafts = if (outcome.offerConsumed) it.requestDrafts.copy(txCode = "") else it.requestDrafts,
                        deferredCredentials = (it.deferredCredentials + outcome.deferredCredentials)
                            .associateBy(WalletDemoDeferredCredential::id).values.toList(),
                        lastReceivedCredentialIds = progress.storedCredentialIds,
                        issuanceReceipt = if (outcome.offerConsumed) WalletDemoIssuanceReceipt(
                            issuer, outcome.deferredCredentials.map { pending -> pending.id }.toSet(), outcome.problem(),
                            sessionId = sessionId ?: outcome.deferredCredentials.firstOrNull()?.sessionId,
                        ) else if (restored != null) null else it.issuanceReceipt,
                        receiveCompleted = false,
                    )
                }
                val credentials = readReceiptSummaries(outcome.storedCredentialIds, ready.credentials)
                currentCoroutineContext().ensureActive()
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.copy(session = it.sessionWithCredentials(credentials)).withReceiveFailure(
                        WalletDisplayText.failure(WalletDisplayText.ReceiveFailed, progress.messageWithProgress()),
                        shownInReceipt = outcome.offerConsumed,
                    )
                }
                return
            }
        }
        issuanceSession.compareAndSet(active, null)
        var detailsError: String? = null
        val credentials = try { wallet.listCredentialSummaries() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            readConfirmedRows(ids, ready.credentials).also { rows ->
                if (ids.any { id -> rows.none { it.id == id } }) {
                    detailsError = WalletDisplayText.ReceivedCredentialsUnavailable
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (!isCurrent(request)) return
        val receivedCredentialIds = resolvedReceivedCredentialIds(
            returnedCredentialIds = ids,
            previousCredentials = ready.credentials,
            refreshedCredentials = credentials,
        )
        if (receivedCredentialIds.isEmpty()) {
            updateIfCurrent(request, WalletOperationState.Receiving) {
                it.copy(
                    session = it.sessionWithCredentials(credentials),
                    offerPreview = null,
                    authorizationRequestUrl = null,
                    lastReceivedCredentialIds = emptyList(),
                    issuanceReceipt = null,
                    receiveCompleted = false,
                    operation = WalletOperationState.Failed(
                        WalletDisplayText.failure(
                            WalletDisplayText.ReceiveFailed,
                            WalletDisplayText.ReceivedCredentialsUnavailable,
                        ),
                        WalletDemoTab.Receive,
                    ),
                ).withPublishedStatus()
            }
            return
        }
        updateIfCurrent(request, WalletOperationState.Receiving) {
            it.copy(
                session = it.sessionWithCredentials(credentials),
                offerPreview = null,
                authorizationRequestUrl = null,
                requestDrafts = it.requestDrafts.copy(offerUrl = "", txCode = ""),
                operation = WalletOperationState.Succeeded(
                    WalletDisplayText.receivedCredentials(receivedCredentialIds.size),
                    WalletDemoTab.Receive,
                ),
                lastReceivedCredentialIds = receivedCredentialIds,
                issuanceReceipt = WalletDemoIssuanceReceipt(issuer, detailsError = detailsError),
                receiveCompleted = detailsError == null && receivedCredentialIds.all { id -> credentials.any { it.id == id } },
                receiveNavigationResetKey = it.receiveNavigationResetKey + 1,
                selectedTab = WalletDemoTab.Receive,
            ).withPublishedStatus()
        }
    }

    fun resumeDeferredCredential(deferredCredentialId: String) {
        val current = _state.value
        val ready = current.session as? WalletSessionState.Ready ?: return
        if (current.isBusy) return
        val request = ReceiveRequest(current.requestDrafts.offerUrl.trim(), current.receiveNavigationResetKey)
        val pending = current.deferredCredentials.firstOrNull { it.id == deferredCredentialId } ?: return
        if (!pending.status.canResume) return
        val priorReceipt = current.issuanceReceipt?.takeIf { deferredCredentialId in it.pendingIds }
        if (priorReceipt != null && !priorReceipt.contains(pending)) return
        val priorIds = current.lastReceivedCredentialIds.takeIf { priorReceipt != null }.orEmpty()
        val sessionId = priorReceipt?.sessionId ?: pending.sessionId
        val priorProblem = priorReceipt?.problem.takeUnless { priorReceipt?.problemDeliveryId == deferredCredentialId }
        fun receipt(replacements: List<WalletDemoDeferredCredential>, problem: WalletDemoIssuanceProblem? = null) =
            WalletDemoIssuanceReceipt(priorReceipt?.issuer,
                priorReceipt?.pendingIds.orEmpty() - deferredCredentialId + replacements.map { it.id },
                priorProblem ?: problem, sessionId = sessionId,
                problemDeliveryId = if (priorProblem != null) priorReceipt?.problemDeliveryId else deferredCredentialId.takeIf { problem != null })
        if (!_state.compareAndSet(current, current.copy(operation = WalletOperationState.Receiving))) return

        receiveJob = scope.launch(dispatcher) {
            try {
                val result = wallet.resumeDeferredIssuance(deferredCredentialId)
                val outcome = result.withContinuations(readContinuations(result, resuming = true), resuming = pending)
                currentCoroutineContext().ensureActive()
                if (!isCurrent(request)) return@launch
                when (outcome) {
                    is WalletDemoIssuanceOutcome.Stored -> {
                        var detailsError: String? = null
                        val credentials = try { wallet.listCredentialSummaries() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            readConfirmedRows((priorIds + outcome.credentialIds).distinct(), ready.credentials).also { rows ->
                                if ((priorIds + outcome.credentialIds).distinct().any { id -> rows.none { it.id == id } }) {
                                    detailsError = WalletDisplayText.ReceivedCredentialsUnavailable
                                }
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        updateIfCurrent(request, WalletOperationState.Receiving) {
                            val remainingDeferred = it.deferredCredentials.filterNot { pending -> pending.id == deferredCredentialId }
                            val received = outcome.credentialIds.isNotEmpty() && receipt(emptyList()).pendingIds.isEmpty()
                                && receipt(emptyList()).problem == null
                                && detailsError == null
                                && (priorIds + outcome.credentialIds).all { id -> credentials.any { it.id == id } }
                            it.copy(
                                session = it.sessionWithCredentials(credentials),
                                deferredCredentials = remainingDeferred,
                                lastReceivedCredentialIds = (priorIds + outcome.credentialIds).distinct(),
                                issuanceReceipt = receipt(emptyList()).copy(detailsError = detailsError),
                                receiveCompleted = received,
                                offerPreview = if (received) null else it.offerPreview,
                                requestDrafts = if (received) {
                                    it.requestDrafts.copy(offerUrl = "", txCode = "")
                                } else {
                                    it.requestDrafts
                                },
                                receiveNavigationResetKey = if (received) {
                                    it.receiveNavigationResetKey + 1
                                } else {
                                    it.receiveNavigationResetKey
                                },
                                selectedTab = WalletDemoTab.Receive,
                                operation = WalletOperationState.Succeeded(
                                    WalletDisplayText.receivedCredentials(outcome.credentialIds.size),
                                    WalletDemoTab.Receive,
                                ),
                            ).withPublishedStatus()
                        }
                    }
                    is WalletDemoIssuanceOutcome.Deferred -> {
                        val credentials = readReceiptSummaries(outcome.storedCredentialIds, ready.credentials)
                        currentCoroutineContext().ensureActive()
                        updateIfCurrent(request, WalletOperationState.Receiving) {
                            it.copy(
                                session = it.sessionWithCredentials(credentials),
                                lastReceivedCredentialIds = (priorIds + outcome.storedCredentialIds).distinct(),
                                issuanceReceipt = receipt(outcome.credentials),
                                deferredCredentials = (
                                    it.deferredCredentials.filterNot { pending -> pending.id == deferredCredentialId } + outcome.credentials
                                    ).distinctBy(WalletDemoDeferredCredential::id),
                                operation = WalletOperationState.Succeeded(
                                    requireNotNull(outcome.partialProgressSummary()), WalletDemoTab.Receive),
                            ).withPublishedStatus()
                        }
                    }
                    WalletDemoIssuanceOutcome.Cancelled -> updateIfCurrent(request, WalletOperationState.Receiving) {
                        it.copy(
                            deferredCredentials = it.deferredCredentials.filterNot { it.id == deferredCredentialId },
                            issuanceReceipt = receipt(emptyList()),
                            operation = WalletOperationState.Succeeded(
                                WalletDisplayText.CredentialOfferDeclined,
                                WalletDemoTab.Receive,
                            ),
                        ).withPublishedStatus()
                    }
                    is WalletDemoIssuanceOutcome.Failed -> {
                        updateIfCurrent(request, WalletOperationState.Receiving) {
                            it.copy(
                                deferredCredentials = (it.deferredCredentials.filterNot { pending -> pending.id == deferredCredentialId }
                                    + outcome.deferredCredentials).distinctBy(WalletDemoDeferredCredential::id),
                                lastReceivedCredentialIds = (priorIds + outcome.storedCredentialIds).distinct(),
                                issuanceReceipt = receipt(outcome.deferredCredentials, outcome.problem()),
                            )
                        }
                        val credentials = readReceiptSummaries(outcome.storedCredentialIds, ready.credentials)
                        currentCoroutineContext().ensureActive()
                        updateIfCurrent(request, WalletOperationState.Receiving) {
                            it.copy(session = it.sessionWithCredentials(credentials)).withReceiveFailure(
                                WalletDisplayText.failure(WalletDisplayText.ReceiveFailed, outcome.messageWithProgress()),
                                shownInReceipt = priorReceipt?.problem == null,
                            )
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.withFailedOperation(WalletDisplayText.failure(WalletDisplayText.ReceiveFailed, error), WalletDemoTab.Receive)
                }
            }
        }
    }

    private suspend fun readReceiptSummaries(ids: List<String>, previous: List<WalletDemoCredential>): List<WalletDemoCredential> {
        if (ids.isEmpty()) return previous
        return try { wallet.listCredentialSummaries() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { readConfirmedRows(ids, previous) }
    }

    private suspend fun readConfirmedRows(ids: List<String>, previous: List<WalletDemoCredential>): List<WalletDemoCredential> {
        val remaining = previous.filterNot { it.id in ids }
        val readable = ids.distinct().mapNotNull { id ->
            try {
                wallet.credential(id)?.let { row ->
                    row.copy(label = row.toCardDisplayData().title, content = CredentialContent.Inventory("{}"))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        }
        return remaining + readable
    }

    private suspend fun readContinuations(
        outcome: WalletDemoIssuanceOutcome, signingReview: WalletDemoIssuanceOutcome.Failed? = null,
        resuming: Boolean = false,
    ): List<WalletDemoDeferredCredential>? {
        val hasPending = when (outcome) {
            is WalletDemoIssuanceOutcome.Deferred -> outcome.credentials.isNotEmpty()
            is WalletDemoIssuanceOutcome.Failed -> outcome.deferredCredentials.isNotEmpty()
            else -> false
        }
        return if (resuming || hasPending || !signingReview?.deferredCredentials.isNullOrEmpty()) {
            try { wallet.listDeferredIssuance() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null } // A failed read cannot establish that an earlier delivery settled.
        } else null
    }

    // A browser return can require a new authorization or signing after the app lost its in-memory offer.
    private suspend fun restoreIssuanceReview(
        request: ReceiveRequest, active: ActiveIssuance, outcome: WalletDemoIssuanceOutcome.Failed,
    ): WalletDemoIssuanceReview? {
        val retry = requireNotNull(outcome.retry)
        val review = try {
            wallet.pendingReview(retry)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            showMissingIssuanceReview(request, outcome, retry = true)
            return null
        }
        currentCoroutineContext().ensureActive()
        if (!isCurrent(request)) return null
        if (review == null) {
            issuanceSession.compareAndSet(active, null)
            showMissingIssuanceReview(request, outcome, retry = false)
        }
        val redirect = (retry as? WalletDemoIssuanceRetry.Offer)?.registeredRedirectUri ?: return review
        return review?.copy(session = review.session.copy(registeredRedirectUri = redirect))
    }

    private fun showMissingIssuanceReview(
        request: ReceiveRequest, outcome: WalletDemoIssuanceOutcome.Failed, retry: Boolean,
    ) {
        val message = if (retry) "Could not load the review. Refresh status to try again."
            else "This review is no longer available."
        updateIfCurrent(request, WalletOperationState.Receiving) { state ->
            state.copy(
                lastReceivedCredentialIds = outcome.storedCredentialIds,
                deferredCredentials = (state.deferredCredentials + outcome.deferredCredentials).distinctBy { it.id },
                issuanceReceipt = WalletDemoIssuanceReceipt(
                    pendingIds = outcome.deferredCredentials.map { it.id }.toSet(),
                    problem = WalletDemoIssuanceProblem(message).takeUnless { retry },
                    detailsError = message.takeIf { retry },
                    pendingReview = outcome.takeIf { retry },
                    sessionId = outcome.retry?.sessionId,
                ),
            ).withReceiveFailure(message, shownInReceipt = true)
        }
    }

    private data class LocalIssuance(
        val pending: List<WalletDemoDeferredCredential>,
        val cards: List<WalletDemoCredential>,
        val evidence: DeliveryEvidence,
    )

    private suspend fun readLocalIssuance(current: WalletDemoUiState): LocalIssuance {
        val pending = wallet.listDeferredIssuance()
        val signing = current.offerPreview?.signingReview
        val receipt = current.issuanceReceipt
        val expected = signing?.deferredCredentials?.map { it.id }?.toSet() ?: receipt?.pendingIds.orEmpty()
        val evidence = deliveryEvidence(signing?.retry?.sessionId ?: receipt?.sessionId, expected, wallet::deliveryResults)
        val ids = (current.lastReceivedCredentialIds + evidence.savedIds).distinct()
        val previous = (current.session as WalletSessionState.Ready).credentials
        val cards = if (ids.isEmpty()) wallet.listCredentialSummaries() else readReceiptSummaries(ids, previous)
        return LocalIssuance(pending, cards, evidence)
    }

    private fun WalletDemoUiState.withLocalIssuance(local: LocalIssuance): WalletDemoUiState {
        val preview = offerPreview
        val refreshed = copy(
            session = sessionWithCredentials(local.cards),
            deferredCredentials = local.pending,
            lastReceivedCredentialIds = (lastReceivedCredentialIds + local.evidence.savedIds).distinct(),
            offerPreview = preview?.copy(signingReview = preview.signingReview?.withPendingDeliveries(local.evidence)),
            issuanceReceipt = issuanceReceipt?.let(local.evidence::reconcile),
        )
        return refreshed.copy(receiveCompleted = refreshed.offerPreview == null && refreshed.issuanceReceiptComplete())
    }

    /** Observe another writer's progress without polling the issuer or repeating a local save. */
    fun refreshIssuanceStatus() {
        val current = _state.value
        if (current.session !is WalletSessionState.Ready || current.isBusy) return
        val request = ReceiveRequest(current.requestDrafts.offerUrl.trim(), current.receiveNavigationResetKey)
        if (!_state.compareAndSet(current, current.copy(operation = WalletOperationState.Receiving))) return
        receiveJob = scope.launch(dispatcher) {
            try {
                current.issuanceReceipt?.pendingReview?.let {
                    completeIssuanceOutcome(current.session, request, it)
                    return@launch
                }
                val refreshed = readLocalIssuance(current)
                currentCoroutineContext().ensureActive()
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.withLocalIssuance(refreshed).copy(
                        operation = WalletOperationState.Succeeded("Receiving status updated", WalletDemoTab.Receive)
                    ).withPublishedStatus()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.withFailedOperation(WalletDisplayText.failure("Could not refresh receiving status", error), WalletDemoTab.Receive)
                }
            }
        }
    }

    /** The provider consumed the callback exactly once. Restore review from the returned session, never the URI. */
    suspend fun showRecoveredIssuance(outcome: WalletDemoIssuanceOutcome, redirectUri: String? = null) = withContext(dispatcher) {
        val current = state.first {
            it.auth == WalletAuthState.Unlocked && it.session is WalletSessionState.Ready &&
                !it.isBusy && it.offerPreview == null && it.presentationReview == null && issuanceSession.value == null
        }
        val request = ReceiveRequest(current.requestDrafts.offerUrl.trim(), current.receiveNavigationResetKey)
        val submitted = ActiveIssuance.Submitted(null)
        if (!issuanceSession.compareAndSet(null, submitted)) return@withContext
        if (!_state.compareAndSet(current, current.copy(selectedTab = WalletDemoTab.Receive, operation = WalletOperationState.Receiving))) {
            issuanceSession.compareAndSet(submitted, null)
            return@withContext
        }
        completeIssuanceOutcome(current.session as WalletSessionState.Ready, request, outcome.withBrowserRegistration(redirectUri))
    }

    fun authorizationRequestOpened() { _state.update { it.copy(authorizationRequestUrl = null) } }

    private fun continueAuthorization(callbackUri: String) {
        if (!_state.value.canAcceptExternalRequest) return
        if (issuanceSession.value == null) {
            wallet.pendingAuthorizationId()?.let { id ->
                issuanceSession.compareAndSet(null, ActiveIssuance.AwaitingBrowserReturn(null, id))
            }
        }
        val active = issuanceSession.value
        if (active == null) {
            _state.update { current ->
                if (canOpenExternalRequest() && current.externalFlow == null && !current.isBusy && current.offerPreview == null && current.presentationReview == null) {
                    current.copy(externalFlow = WalletExternalFlow.UnavailableCallback(callbackUri), selectedTab = WalletDemoTab.Receive)
                } else current
            }
            return
        }
        val authorizationId = (active as? ActiveIssuance.AwaitingBrowserReturn)?.authorizationId ?: return
        val current = _state.value
        val ready = current.session as? WalletSessionState.Ready
        if (ready == null) {
            pendingAuthorizationCallback = callbackUri
            return
        }
        pendingAuthorizationCallback = null
        val request = ReceiveRequest(current.requestDrafts.offerUrl.trim(), current.receiveNavigationResetKey)
        if (!_state.compareAndSet(
                current,
                current.copy(
                    selectedTab = WalletDemoTab.Receive,
                    operation = WalletOperationState.Receiving,
                ),
            )
        ) {
            return
        }
        receiveJob = scope.launch(dispatcher) {
            val submitted = ActiveIssuance.Submitted(active.session)
            if (!issuanceSession.compareAndSet(active, submitted)) return@launch
            try {
                val result = wallet.completeAuthorization(authorizationId, callbackUri)
                // A rejected reply or failed read can leave the original browser continuation unclaimed.
                if (result is WalletDemoIssuanceOutcome.Failed && wallet.pendingAuthorizationId() == authorizationId &&
                    result.signing == null && result.storedCredentialIds.isEmpty() && result.deferredCredentials.isEmpty()
                ) {
                    issuanceSession.compareAndSet(submitted, active)
                    updateIfCurrent(request, WalletOperationState.Receiving) {
                        it.withFailedOperation(WalletDisplayText.failure(WalletDisplayText.ReceiveFailed, result.message), WalletDemoTab.Receive)
                    }
                    return@launch
                }
                completeIssuanceOutcome(ready, request, result)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                if (wallet.pendingAuthorizationId() == authorizationId) issuanceSession.compareAndSet(submitted, active)
                updateIfCurrent(request, WalletOperationState.Receiving) {
                    it.withFailedOperation(
                        WalletDisplayText.failure(WalletDisplayText.ReceiveFailed, error),
                        WalletDemoTab.Receive,
                    )
                }
            }
        }
    }

    private fun flushPendingAuthorizationCallback() {
        val callback = pendingAuthorizationCallback ?: return
        continueAuthorization(callback)
    }

    private fun isCurrent(request: ReceiveRequest): Boolean =
        _state.value.let {
            it.receiveNavigationResetKey == request.navigationResetKey &&
                it.requestDrafts.offerUrl.trim() == request.offerUrl
        }

    private inline fun updateIfCurrent(
        request: ReceiveRequest,
        expectedOperation: WalletOperationState,
        transform: (WalletDemoUiState) -> WalletDemoUiState,
    ): Boolean {
        while (true) {
            val current = _state.value
            if (
                current.receiveNavigationResetKey != request.navigationResetKey ||
                current.requestDrafts.offerUrl.trim() != request.offerUrl ||
                current.operation != expectedOperation
            ) {
                return false
            }
            if (_state.compareAndSet(current, transform(current))) return true
        }
    }

    private data class ReceiveRequest(
        val offerUrl: String,
        val navigationResetKey: Int,
    )

    fun previewPresentation() = presentation.previewPresentation()

    fun togglePresentationCredential(selection: WalletDemoPresentationCredentialSelection) = presentation.togglePresentationCredential(selection)

    fun togglePresentationDisclosures(changes: Set<WalletDemoPresentationDisclosureSelection>) = presentation.togglePresentationDisclosures(changes)

    fun retryPresentationClaimReview() = presentation.retryPresentationClaimReview()

    fun submitPresentation(submission: WalletDemoPresentationSubmission) = presentation.submitPresentation(submission)

    fun cancelPresentationReview() = presentation.cancelPresentationReview()

    fun rejectPresentation() = presentation.rejectPresentation()

    private fun cancelIssuance() {
        val active = issuanceSession.getAndUpdate { null } ?: return
        val session = active.session ?: return
        // A submitted grant may have created deliveries before its result reaches the review.
        scope.launch(dispatcher) {
            runCatching {
                if (active is ActiveIssuance.Submitted) wallet.declineSigning(session.id)
                else wallet.cancelIssuance(session.id)
            }
        }
    }

    private fun discardPresentationPreview(previewHandle: WalletDemoPresentationPreviewHandle?) {
        if (previewHandle == null) return
        scope.launch(dispatcher) {
            runCatching { wallet.discardPresentationPreview(previewHandle) }
        }
    }

    private fun cancelActiveWalletWork() {
        credentialStatusRefreshJob?.cancel()
        announcedCredentialStatuses.clear()
        pendingCredentialStatusNotices.clear()
        receiveJob?.cancel()
        cancelIssuance()
        presentation.cancelWork()
        val previous = _state.value
        discardPresentationPreview(previous.activePresentationPreviewHandle())
    }

    private inline fun getAndUpdateState(
        transform: (WalletDemoUiState) -> WalletDemoUiState,
    ): WalletDemoUiState {
        while (true) {
            val previous = _state.value
            if (_state.compareAndSet(previous, transform(previous))) return previous
        }
    }

    fun refreshIdentityDetails() {
        val session = _state.value.session as? WalletSessionState.Ready ?: return
        if (_state.value.identityBusy) return
        fun isCurrentWallet(): Boolean = (_state.value.session as? WalletSessionState.Ready)?.let {
            it.did == session.did && it.keyId == session.keyId
        } == true
        _state.update { it.copy(identityProgress = "Loading signing key details…", identityError = null, identityDetails = WalletDemoIdentityDetailsState.Loading) }
        scope.launch(dispatcher) {
            try {
                val details = wallet.identityDetails()
                if (isCurrentWallet()) _state.update {
                    it.copy(identityDetails = details?.let(WalletDemoIdentityDetailsState::Available)
                        ?: WalletDemoIdentityDetailsState.Unsupported)
                }
            } catch (cause: CancellationException) { throw cause }
            catch (cause: Exception) {
                if (isCurrentWallet()) _state.update {
                    it.copy(identityDetails = WalletDemoIdentityDetailsState.Failed(
                        "Could not load the signing key details. Try again."))
                }
            } finally { _state.update { it.copy(identityProgress = null) } }
        }
    }

    fun performIdentityAction(choiceId: String) {
        val session = _state.value.session as? WalletSessionState.Ready ?: return
        if (_state.value.identityBusy) return
        val choice = (_state.value.identityDetails as? WalletDemoIdentityDetailsState.Available)
            ?.details?.choices?.find { it.id == choiceId } ?: return
        fun isCurrentWallet(): Boolean = (_state.value.session as? WalletSessionState.Ready)?.let {
            it.did == session.did && it.keyId == session.keyId
        } == true
        _state.update { it.copy(identityError = null,
            identityProgress = if (choice.destructive) "Deleting key backup…" else "Backing up signing key…") }
        scope.launch(dispatcher) {
            try {
                wallet.chooseIdentity(choiceId)
                val details = wallet.identityDetails()
                if (isCurrentWallet()) _state.update { it.copy(identityDetails = details?.let(WalletDemoIdentityDetailsState::Available)
                    ?: WalletDemoIdentityDetailsState.Unsupported) }
            } catch (cause: CancellationException) { throw cause }
            catch (cause: Exception) {
                if (isCurrentWallet()) _state.update { it.copy(identityError = (cause as? WalletDemoKeyOperationException)?.message
                    ?: if (choice.destructive) "Could not delete the key backup. Try again." else "Could not back up the signing key. Try again.") }
            } finally { if (isCurrentWallet()) _state.update { it.copy(identityProgress = null) } }
        }
    }

    fun chooseIdentity(choiceId: String, provider: WalletDemoProviderDraft = WalletDemoProviderDraft()) {
        val setup = (_state.value.session as? WalletSessionState.IdentitySetup)?.setup as? WalletDemoIdentitySetup.Choose
        val option = setup?.options?.find { it.id == choiceId } ?: return
        runIdentityChoice(if (option.restoring) "Restoring key…" else "Creating key…") {
            if (_state.value.walletProviderSetup != null) {
                val preferences = checkNotNull(walletProviderPreferences)
                try {
                    walletProviderMutex.withLock { preferences.stage(provider.choice, provider.bearerToken) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    throw WalletDemoKeyOperationException("Could not save the Wallet Provider settings. Check the provider and try again.")
                }
            }
            wallet.chooseIdentity(choiceId)
        }
    }
    fun cancelIdentity(identityId: String) = runIdentityChoice("Cancelling setup…") { wallet.cancelIdentity(identityId) }
    fun resumeSigningIdentity(identityId: String) = runIdentityChoice("Resuming setup…") { wallet.resumeSigningIdentity(identityId) }
    fun refreshIdentityChoices() {
        val session = _state.value.session as? WalletSessionState.IdentitySetup ?: return
        if (_state.value.identityBusy) return
        _state.update { it.copy(identityProgress = "Loading signing key options…") }
        scope.launch(dispatcher) {
            try {
                val setup = identitySetup()
                if (_state.value.session !== session) return@launch
                _state.update { it.copy(session = setup?.let(WalletSessionState::IdentitySetup)
                    ?: WalletSessionState.NotBootstrapped, warning = null) }
                if (setup == null) bootstrapIfNeeded()
            } catch (cause: CancellationException) { throw cause }
            catch (cause: Exception) {
                if (_state.value.session === session) _state.update {
                    it.copy(warning = "Signing key options could not be loaded. Try again.")
                }
            } finally { _state.update { it.copy(identityProgress = null) } }
        }
    }

    private suspend fun identitySetup(): WalletDemoIdentitySetup? {
        val setup = wallet.identitySetup()?.withPreferredApproval()
        if (setup is WalletDemoIdentitySetup.Choose && _state.value.walletProviderSetup != null) {
            walletProviderMutex.withLock { walletProviderPreferences?.discardStagedSession() }
        }
        return setup
    }

    // The platform adapter supplies its default; the app owns the persisted user preference.
    private fun WalletDemoIdentitySetup.withPreferredApproval(): WalletDemoIdentitySetup =
        if (this is WalletDemoIdentitySetup.Choose && preferredApproval != null)
            copy(preferredApproval = _state.value.selectedSigningProtection.approvalChoice()) else this

    private fun runIdentityChoice(progress: String, action: suspend () -> Unit) {
        if (_state.value.identityBusy || _state.value.session !is WalletSessionState.IdentitySetup) return
        _state.update { it.copy(identityProgress = progress, warning = null) }
        scope.launch(dispatcher) {
            try {
                try { action() }
                catch (cause: CancellationException) { throw cause }
                catch (cause: Exception) { _state.update { it.copy(warning = keyOperationFailure(cause)) } }
                val setup = identitySetup()
                _state.update { it.copy(session = setup?.let(WalletSessionState::IdentitySetup) ?: WalletSessionState.NotBootstrapped) }
                if (setup == null) bootstrapIfNeeded()
            } catch (cause: CancellationException) { throw cause }
            catch (cause: Exception) { _state.update { it.copy(warning = keyOperationFailure(cause)) } }
            finally { _state.update { it.copy(identityProgress = null) } }
        }
    }

    fun retryOpeningWallet() {
        if (_state.value.auth == WalletAuthState.Unlocked && _state.value.session is WalletSessionState.Failed) bootstrapIfNeeded()
    }

    private fun bootstrapIfNeeded() {
        if (_state.value.auth != WalletAuthState.Unlocked || _state.value.session is WalletSessionState.Resetting ||
            walletResetJob?.isActive == true) return
        if (_state.value.session is WalletSessionState.Ready) {
            refreshDigitalCredentialRegistration()
            return
        }
        if (_state.value.session is WalletSessionState.Bootstrapping) return
        val generation = loadingGeneration.value
        val loadingStopped = loadingCancellationJob
        _state.update { it.copy(session = WalletSessionState.Bootstrapping, operation = WalletOperationState.Idle) }
        bootstrapJob = scope.launch(dispatcher) {
            loadingStopped?.join()
            ensureCurrentLoading(generation)
            val setup = runCatching { identitySetup() }.getOrElse { error ->
                if (error is CancellationException) throw error
                ensureCurrentLoading(generation)
                _state.update {
                    if (it.auth == WalletAuthState.Unlocked && loadingGeneration.value == generation)
                        it.copy(session = WalletSessionState.Failed(keyOperationFailure(error))) else it
                }
                return@launch
            }
            ensureCurrentLoading(generation)
            if (setup != null) {
                _state.update {
                    if (it.auth == WalletAuthState.Unlocked && loadingGeneration.value == generation)
                        it.copy(session = WalletSessionState.IdentitySetup(setup)) else it
                }
                return@launch
            }
            runCatching {
                val choice = walletProviderMutex.withLock { walletProviderPreferences?.finishSetup() }
                val result = wallet.bootstrap(_state.value.selectedSigningProtection)
                val credentials = wallet.listCredentialSummaries()
                val deferred = wallet.listDeferredIssuance()
                ensureCurrentLoading(generation)
                val selection = signingProtectionMode.resolve(result.signingProtection)
                signingProtectionStore.save(selection)
                val preferences = walletProviderPreferences
                _state.update {
                    if (it.auth != WalletAuthState.Unlocked || loadingGeneration.value != generation) return@update it
                    it.copy(
                        walletProviderSetup = preferences?.takeIf { it.needsRepair(choice) }?.setup(choice),
                        walletProvider = preferences?.providerFor(choice),
                        session = WalletSessionState.Ready(
                            did = result.did,
                            keyId = result.keyId,
                            publicJwk = result.publicJwk,
                            signingProtection = result.signingProtection,
                            credentials = credentials,
                        ),
                        operation = WalletOperationState.Idle,
                        warning = result.warning,
                        selectedSigningProtection = signingProtectionMode.resolve(result.signingProtection),
                        deferredCredentials = deferred,
                        signingProtectionReprovisionTarget = null,
                    ).withPublishedStatus()
                }
            }.onSuccess {
                showBiometricSigningWarningIfNeeded(foregroundSequence.takeIf { it > 0 })
                flushPendingAuthorizationCallback()
                refreshDigitalCredentialRegistration()
            }.onFailure { error ->
                if (error is CancellationException) throw error
                ensureCurrentLoading(generation)
                _state.update {
                    if (it.auth != WalletAuthState.Unlocked || loadingGeneration.value != generation) return@update it
                    it.copy(
                        session = WalletSessionState.Failed(WalletDisplayText.failure(WalletDisplayText.BootstrapFailed, error)),
                        operation = WalletOperationState.Idle,
                    ).withPublishedStatus()
                }
            }
        }
    }

    private suspend fun ensureCurrentLoading(generation: Long) {
        currentCoroutineContext().ensureActive()
        if (loadingGeneration.value != generation) throw CancellationException("Wallet loading was superseded")
    }

    private fun refreshDigitalCredentialRegistration() {
        val state = _state.value
        if (state.auth != WalletAuthState.Unlocked || state.session !is WalletSessionState.Ready ||
            state.isChangingSigningProtection || walletResetJob?.isActive == true || registrationJob?.isActive == true) return
        val generation = loadingGeneration.value
        val loadingStopped = loadingCancellationJob
        registrationJob = scope.launch(dispatcher) {
            loadingStopped?.join()
            ensureCurrentLoading(generation)
            try {
                wallet.refreshDigitalCredentialRegistration()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Local cards remain usable. Unlock/foreground retries from the current store.
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun cancelLoading(): Job {
        statusReviewOwner?.let(::cancelReviewStatusRefresh)
        loadingGeneration.update { it + 1 }
        _state.update { it.copy(credentialStatusContext = loadingGeneration.value,
            credentialStatuses = it.credentialStatuses.copy(readState = it.credentialStatuses.readState.awaitingRead), checkingCredentialStatuses = false,
            presentationStatusRefresh = null) }
        val work = listOfNotNull(bootstrapJob, registrationJob, credentialStatusRefreshJob, storeRefreshJob)
        val previous = loadingCancellationJob
        bootstrapJob = null
        registrationJob = null
        storeRefreshJob = null
        // Socket cancellation belongs on the worker dispatcher, and deletion must await cleanup.
        return scope.launch(dispatcher, start = CoroutineStart.ATOMIC) {
            previous?.join()
            work.forEach { it.cancel() }
            work.joinAll()
        }.also { loadingCancellationJob = it }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun refreshBiometricSigningAvailability(warningSequence: Long? = null) {
        val previous = biometricSigningAvailabilityJob
        // Cancel on the background dispatcher. Closing the previous call from the main
        // thread makes the Android HTTP engine throw NetworkOnMainThreadException.
        // ATOMIC still enters when this refresh is cancelled before dispatch.
        biometricSigningAvailabilityJob = scope.launch(dispatcher, start = CoroutineStart.ATOMIC) {
            try {
                previous?.cancelAndJoin()
            } catch (_: CancellationException) {
                ensureActive()
            } catch (_: Throwable) {
                // A completion handler can fail while the socket closes. This check still runs.
            }
            ensureActive()
            val availability = try {
                wallet.signingProtectionAvailability(
                    (_state.value.session as? WalletSessionState.Ready)?.signingProtection
                        ?.takeIf { it.requiresBiometrics } ?: WalletDemoSigningProtection.Biometric,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                WalletDemoSigningProtectionAvailability.Unsupported
            }
            ensureActive()
            _state.update {
                it.copy(
                    biometricSigningAvailability = availability,
                    signingProtectionWarning = if (availability == WalletDemoSigningProtectionAvailability.Available) {
                        null
                    } else {
                        it.signingProtectionWarning
                    },
                )
            }
            showBiometricSigningWarningIfNeeded(warningSequence)
        }
    }

    private fun showBiometricSigningWarningIfNeeded(warningSequence: Long?) {
        val sequence = warningSequence ?: return
        if (lastWarnedForegroundSequence == sequence) return
        val state = _state.value
        val applied = (state.session as? WalletSessionState.Ready)?.signingProtection
        val availability = state.biometricSigningAvailability ?: return
        if (state.auth != WalletAuthState.Unlocked ||
            applied?.requiresBiometrics != true ||
            availability == WalletDemoSigningProtectionAvailability.Available
        ) {
            return
        }
        lastWarnedForegroundSequence = sequence
        _state.update {
            it.copy(
                signingProtectionWarning = WalletDisplayText.biometricSigningUnavailable(
                    availability = availability,
                    canChooseNoBiometricSigning = signingProtectionMode.allows(WalletDemoSigningProtection.None),
                ),
            )
        }
    }

    private fun setSigningProtectionError(
        error: Throwable,
        previousSelection: WalletDemoSigningProtection,
    ) {
        _state.update {
            it.copy(
                selectedSigningProtection = previousSelection,
                isChangingSigningProtection = false,
                signingProtectionError = WalletDisplayText.failure(
                    WalletDisplayText.SigningProtectionChangeFailed,
                    error,
                ),
            )
        }
    }

    private fun WalletDemoUiState.walletReplacementState(
        session: WalletSessionState,
        selectedSigningProtection: WalletDemoSigningProtection,
        signingProtectionReprovisionTarget: WalletDemoSigningProtection? = null,
    ): WalletDemoUiState = copy(
        session = session,
        selectedSigningProtection = selectedSigningProtection,
        pendingSigningProtectionChange = null,
        signingProtectionReprovisionTarget = signingProtectionReprovisionTarget,
        isChangingSigningProtection = false,
        signingProtectionError = null,
        operation = WalletOperationState.Idle,
        externalFlow = null,
        incomingLinkNotice = null,
        requestDrafts = WalletRequestDrafts(),
        offerPreview = null,
        authorizationRequestUrl = null,
        deferredCredentials = emptyList(),
        lastReceivedCredentialIds = emptyList(),
        issuanceReceipt = null,
        receiveCompleted = false,
        receiveNavigationResetKey = receiveNavigationResetKey + 1,
        presentationReview = null,
        paymentReview = WalletDemoPaymentReview.NotRequired,
        claimReview = WalletDemoClaimReview.Legacy,
        selectedPresentationCredentialOptions = emptySet(),
        selectedPresentationDisclosureOptions = emptySet(),
        presentationCompleted = false,
        presentationNavigationResetKey = presentationNavigationResetKey + 1,
        warning = null,
        signingProtectionWarning = null,
        pendingPresentationContinuation = null,
        statusDismissedKey = null,
        statusExpanded = false,
    ).withPublishedStatus()

    private fun setOperationError(prefix: String, error: Throwable, tab: WalletDemoTab) {
        _state.update {
            it.withFailedOperation(WalletDisplayText.failure(prefix, error), tab)
        }
    }

    companion object {
        const val PinLength = WalletAccessController.PinLength
        private val SuccessBannerAutoHide = 4.seconds

    }
}

internal fun WalletDemoUiState.activePresentationPreviewHandle(): WalletDemoPresentationPreviewHandle? =
    presentationReview?.previewHandle()

internal fun WalletDemoPresentationPreviewResult.previewHandle(): WalletDemoPresentationPreviewHandle =
    when (this) {
        is WalletDemoPresentationPreviewResult.Ready -> preview.previewHandle
        is WalletDemoPresentationPreviewResult.Invalid -> error.previewHandle
    }


private fun WalletDemoUiState.withReceiveFailure(message: String, shownInReceipt: Boolean): WalletDemoUiState {
    val failed = withFailedOperation(message, WalletDemoTab.Receive)
    // Suppress only this occurrence. A later delivery or refresh can fail with the same message.
    return if (shownInReceipt) failed.copy(statusDismissedKey = failed.statusBanner(WalletDemoTab.Receive)?.key) else failed
}

internal fun WalletDemoUiState.withFailedOperation(message: String, tab: WalletDemoTab): WalletDemoUiState =
    withPublishedStatus().copy(operation = WalletOperationState.Failed(message = message, tab = tab))

internal fun WalletDemoUiState.withPublishedStatus(): WalletDemoUiState =
    copy(statusOccurrenceId = statusOccurrenceId + 1)
