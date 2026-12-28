package id.walt.walletdemo.compose.android

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.fragment.app.FragmentActivity
import id.walt.walletdemo.compose.logic.DemoNfcTap
import id.walt.walletdemo.compose.logic.WalletDemoTab
import id.walt.walletdemo.compose.logic.WalletLinkKind
import id.walt.walletdemo.compose.logic.matchesWalletAuthorization
import id.walt.walletdemo.compose.logic.DemoWalletConfig
import id.walt.walletdemo.compose.logic.WalletAuthState
import id.walt.walletdemo.compose.logic.WalletDemoController
import id.walt.walletdemo.compose.logic.WalletDemoProximityController
import id.walt.walletdemo.compose.logic.DemoReaderTrustSettingsController
import id.walt.walletdemo.compose.logic.WalletDemoSigningProtectionMode
import id.walt.walletdemo.compose.ui.WalletDemoHost
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

const val WALLET_SIGNING_PROTECTION_MODE_EXTRA =
    "id.walt.walletdemo.compose.android.WALLET_SIGNING_PROTECTION_MODE"

class MainActivity : FragmentActivity() {
    private lateinit var activityModel: WalletDemoActivityModel
    private lateinit var controller: WalletDemoController
    private lateinit var proximityController: WalletDemoProximityController
    private lateinit var readerTrustSettingsController: DemoReaderTrustSettingsController
    private lateinit var walletConfig: DemoWalletConfig
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val onCredentialStoreChanged: () -> Unit = {
        if (::controller.isInitialized) {
            controller.refreshCredentialsFromStore()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )

        walletConfig = demoWalletConfig().let { config ->
            val fixture = "http://localhost:18740"
            val migrationFixture = BuildConfig.DEBUG && BuildConfig.FLAVOR == "preview" &&
                config.migrationProfilesJson?.contains("$fixture/service/") == true
            if (migrationFixture) {
                // The controlled fixture runs behind adb reverse on this explicit QA variant.
                System.setProperty("walt.ssrf.allowLoopback", "true")
            }
            val override = intent.getStringExtra(WALLET_SIGNING_PROTECTION_MODE_EXTRA)
            config.copy(
                developmentHttpOrigins = if (migrationFixture) config.developmentHttpOrigins + fixture else config.developmentHttpOrigins,
                signingProtectionMode = override?.let { WalletDemoSigningProtectionMode.parse(it) } ?: config.signingProtectionMode,
            )
        }
        var createdSession = false
        activityModel = ViewModelProvider(this, viewModelFactory {
            initializer {
                createdSession = true
                WalletDemoActivityModel(applicationContext, walletConfig, this@MainActivity)
            }
        })[WalletDemoActivityModel::class.java]
        activityModel.attach(this)
        controller = activityModel.controller
        proximityController = activityModel.proximityController
        readerTrustSettingsController = activityModel.readerTrustSettingsController
        WalletDemoCredentialStoreNotifier.addListener(onCredentialStoreChanged)
        if (createdSession) handleIntent(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                controller.state.collect { state ->
                    if (state.auth == WalletAuthState.Unlocked && state.backgroundStatusChecks == true &&
                        state.externalFlow == null && state.presentationReview == null) {
                        AndroidCredentialStatusNotifications.requestPermissionOnce(this@MainActivity) { notificationPermission.launch(it) }
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val taps = DemoNfcTap.process
                combine(taps.requests, controller.state, readerTrustSettingsController.state) { tap, _, _ ->
                    tap
                }.collect { tap ->
                    if (tap == null || !taps.consume(tap, controller.state.value, readerTrustSettingsController.state.value)) {
                        return@collect
                    }
                    if (proximityController.state.value.isTerminal) proximityController.dismiss()
                    if (!proximityController.state.value.active) {
                        controller.startNewPresentationFlow()
                        controller.selectTab(WalletDemoTab.Present)
                    }
                    proximityController.startFromNfcTap()
                }
            }
        }

        setContent {
            WalletDemoHost(controller, proximityController, readerTrustSettingsController,
                migrationWallet = activityModel.wallet::migrationWallet, historyWalletId = walletConfig.walletId)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!::controller.isInitialized) return
        // CreateActivity stores into the shared DB; reload so Credentials tab does not stay stale.
        controller.refreshCredentialsFromStore()
        controller.handleApplicationForegrounded()
        activityModel.drainOrphanCreateAuthorization()
    }

    override fun onStop() {
        if (::controller.isInitialized) controller.handleApplicationBackgrounded()
        super.onStop()
    }

    override fun onDestroy() {
        WalletDemoCredentialStoreNotifier.removeListener(onCredentialStoreChanged)
        if (isFinishing && ::proximityController.isInitialized) proximityController.dismiss()
        if (::activityModel.isInitialized) activityModel.detach(this)
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == AndroidCredentialStatusNotifications.OPEN_HOME) {
            controller.handleCredentialStatusNotification()
            return
        }
        val uri = intent?.data ?: return
        if (DigitalCredentialCreateAuthHandoff.deliver(this, uri) != DigitalCredentialCreateAuthHandoff.Delivery.Unmatched) {
            activityModel.drainOrphanCreateAuthorization()
            return
        }
        if (matchesWalletAuthorization(this, walletConfig.walletId, DigitalCredentialCreateAuthHandoff.REDIRECT_URI, uri)) {
            controller.openResolvedLink(uri.toString(), WalletLinkKind.AuthorizationCallback)
        } else controller.handleDeepLink(uri.toString())
    }

}
