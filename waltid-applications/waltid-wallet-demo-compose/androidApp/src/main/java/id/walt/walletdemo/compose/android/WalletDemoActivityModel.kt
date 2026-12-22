package id.walt.walletdemo.compose.android

import android.content.Context
import android.util.Log
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import id.walt.walletdemo.compose.logic.DemoReaderTrustSettingsController
import id.walt.walletdemo.compose.logic.DemoWalletConfig
import id.walt.walletdemo.compose.logic.WalletDemoController
import id.walt.walletdemo.compose.logic.WalletDemoProximityController
import id.walt.walletdemo.compose.logic.createAndroidDemoBiometricAuthenticator
import id.walt.walletdemo.compose.logic.createAndroidDemoPinStore
import id.walt.walletdemo.compose.logic.createAndroidDemoReaderTrustSettingsStore
import id.walt.walletdemo.compose.logic.createAndroidDemoSharingSettingsStore
import id.walt.walletdemo.compose.logic.createAndroidDemoWallet
import id.walt.walletdemo.compose.logic.createAndroidDemoWalletProviderPreferences
import id.walt.walletdemo.compose.logic.sessionScope
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import id.walt.walletdemo.compose.logic.WalletAuthState
import id.walt.walletdemo.compose.logic.WalletSessionState
import id.walt.walletdemo.compose.logic.isBusy

/** Retains the wallet session across configuration changes without retaining its Activity. */
internal class WalletDemoActivityModel(
    context: Context,
    private val config: DemoWalletConfig,
    activity: FragmentActivity,
) : ViewModel() {
    private val applicationContext = context.applicationContext
    private var activityReference = WeakReference(activity)
    private val wallet = createAndroidDemoWallet(applicationContext, config,
        (applicationContext as WalletDemoApplication).issuanceRecovery) { activityReference.get() }
    private val walletScope = wallet.sessionScope(viewModelScope)
    private val sharingSettings = createAndroidDemoSharingSettingsStore(context.applicationContext)

    val readerTrustSettingsController = DemoReaderTrustSettingsController(
        createAndroidDemoReaderTrustSettingsStore(context.applicationContext),
        scope = walletScope,
    )
    val proximityController = WalletDemoProximityController(
        wallet = wallet,
        profileProvider = sharingSettings::proximityTransportProfile,
        approvalModeProvider = sharingSettings::proximityApprovalMode,
        readerTrustSettingsProvider = readerTrustSettingsController::sessionSnapshot,
        scope = walletScope,
    )

    val controller = WalletDemoController(
        wallet = wallet,
        pinStore = createAndroidDemoPinStore(context.applicationContext, config.walletId),
        biometricAuthenticator = createAndroidDemoBiometricAuthenticator { activityReference.get() },
        signingProtectionMode = config.signingProtectionMode,
        signingProtectionStore = config.signingProtectionStore(context.applicationContext),
        sharingSettings = sharingSettings,
        reconcileBackgroundStatusSchedule = { binding ->
            AndroidBackgroundCredentialStatus.reconcile(applicationContext, binding)
        },
        initialForeground = false,
        clearStatusNotification = { AndroidCredentialStatusNotifications.clear(applicationContext) },
        canOpenExternalRequest = { !proximityController.state.value.active },
        scope = walletScope,
        walletProviderPreferences = createAndroidDemoWalletProviderPreferences(applicationContext, config),
    )

    init {
        walletScope.launch {
            AndroidBackgroundCredentialStatus.completed.collect { controller.invalidateBackgroundStatusSnapshot() }
        }
    }

    /** Keep callbacks queued until this account is unlocked. A rotation keeps the same model. */
    private var draining = false

    fun drainOrphanCreateAuthorization() {
        if (draining) return
        draining = true
        walletScope.launch {
            try {
                while (true) {
                    controller.state.first {
                        it.auth == WalletAuthState.Unlocked && it.session is WalletSessionState.Ready &&
                            !it.isBusy && it.offerPreview == null && it.presentationReview == null
                    }
                    val (id, uri) = OrphanAuthorizationCallback.take(config.walletId) ?: return@launch
                    try {
                        val outcome = wallet.completeAuthorization(id, uri)
                        if (outcome.retainsBrowserAuthorization) continue
                        DigitalCredentialCreateAuthHandoff.clear(applicationContext, id)
                        controller.showRecoveredIssuance(outcome, DigitalCredentialCreateAuthHandoff.REDIRECT_URI)
                        WalletDemoCredentialStoreNotifier.notifyChanged()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Log.e("WaltDigitalCredentials", "Could not recover provider authorization")
                    } finally {
                        DigitalCredentialCreateAuthHandoff.release(id)
                    }
                }
            } finally {
                draining = false
            }
        }
    }

    fun attach(activity: FragmentActivity) { activityReference = WeakReference(activity) }

    fun detach(activity: FragmentActivity) {
        if (activityReference.get() === activity) activityReference.clear()
    }
}
