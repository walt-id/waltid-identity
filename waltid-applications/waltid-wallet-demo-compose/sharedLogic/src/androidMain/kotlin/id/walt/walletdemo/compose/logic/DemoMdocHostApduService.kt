package id.walt.walletdemo.compose.logic

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.SystemClock
import id.walt.mdoc.proximity.mobile.AndroidMdocHostApduService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Dedicated ISO mdoc HCE entry point. Wallet-role qualification uses a separate service. */
class DemoMdocHostApduService : AndroidMdocHostApduService() {
    override fun onIdleNdefSelected() {
        val launcher = packageManager.getLaunchIntentForPackage(packageName) ?: return
        DemoNfcTap.process.request()
        launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            startActivity(launcher)
        } catch (_: ActivityNotFoundException) {
            // The user can still open the wallet during the tap window.
        } catch (_: SecurityException) {
            // Some devices restrict background launches. Keep normal manual entry available.
        }
    }
}

/** Only the NFC service can originate this in-process request. Never trust launcher extras. */
class DemoNfcTap internal constructor(private val now: () -> Long) {
    companion object {
        val process = DemoNfcTap(SystemClock::elapsedRealtime)
    }

    class Request internal constructor(internal val timestamp: Long)

    private val pending = MutableStateFlow<Request?>(null)
    val requests = pending.asStateFlow()

    internal fun request() {
        pending.value = Request(now())
    }

    /** Wait through bootstrap and unlock. Drop conflicting taps instead of replaying them later. */
    fun consume(request: Request, wallet: WalletDemoUiState, trust: DemoReaderTrustSettingsUiState): Boolean {
        if (wallet.auth != WalletAuthState.Unlocked || wallet.session !is WalletSessionState.Ready || trust.loading) {
            return false
        }
        return pending.compareAndSet(request, null) && now() - request.timestamp in 0L..60_000L &&
            !wallet.isBusy && wallet.access.pinChange == null && wallet.externalFlow == null &&
            wallet.presentationReview == null && wallet.pendingPresentationContinuation == null &&
            wallet.offerPreview == null && wallet.authorizationRequestUrl == null &&
            wallet.requestDrafts.presentationRequestUrl.isBlank() && !trust.needsRecovery && trust.error == null &&
            !trust.importInProgress && trust.pendingImport == null
    }
}
