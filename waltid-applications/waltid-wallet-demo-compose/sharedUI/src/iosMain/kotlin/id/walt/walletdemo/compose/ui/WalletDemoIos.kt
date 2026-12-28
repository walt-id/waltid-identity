@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package id.walt.walletdemo.compose.ui

import androidx.compose.ui.window.ComposeUIViewController
import androidx.compose.runtime.DisposableEffect
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenanceResult
import id.walt.wallet2.mobile.credentials.refreshDueStatusesForExistingWallet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import id.walt.mdoc.proximity.mobile.NfcHostAvailability
import id.walt.mdoc.proximity.mobile.NfcHostPreparation
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.PreparedNfcHostSession
import id.walt.walletdemo.compose.logic.DemoWalletConfig
import id.walt.walletdemo.compose.logic.WalletDemoController
import id.walt.walletdemo.compose.logic.WalletDemoProximityController
import id.walt.walletdemo.compose.logic.DemoReaderTrustSettingsController
import id.walt.walletdemo.compose.logic.createIosDemoWallet
import id.walt.walletdemo.compose.logic.createIosDemoPinStore
import id.walt.walletdemo.compose.logic.createIosDemoSharingSettingsStore
import id.walt.walletdemo.compose.logic.createIosDemoReaderTrustSettingsStore
import id.walt.walletdemo.compose.logic.createIosDemoBiometricAuthenticator
import id.walt.walletdemo.compose.logic.createIosDemoSigningProtectionStore
import id.walt.walletdemo.compose.logic.createIosDemoWalletProviderPreferences
import id.walt.walletdemo.compose.logic.WalletDemoSigningProtectionMode
import id.walt.walletdemo.compose.logic.sessionScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.UIKit.UIViewController

private var iosControllerScope: CoroutineScope? = null
private var iosController: WalletDemoController? = null
private var iosProximityController: WalletDemoProximityController? = null
private var pendingDeepLink: String? = null
private var pendingCredentialStatusHome = false
private var appForegrounded = false

/**
 * Constructs Compose-framework NFC host results without re-exporting the mobile wallet dependency.
 *
 * Kotlin/Native assigns the same Kotlin declarations different Swift identities in independently
 * linked frameworks. These factories keep the concrete sealed result construction in the framework
 * that owns those identities while the Swift adapter performs only byte and enum conversion.
 */
fun composeNfcHostAvailable(): NfcHostAvailability = NfcHostAvailability.Available

fun composeNfcHostUnavailable(code: String, message: String): NfcHostAvailability =
    NfcHostAvailability.Unavailable(code, message)

fun composeNfcHostReady(session: PreparedNfcHostSession): NfcHostPreparation =
    NfcHostPreparation.Ready(session)

fun composeNfcHostUnavailablePreparation(code: String, message: String): NfcHostPreparation =
    NfcHostPreparation.Unavailable(NfcHostAvailability.Unavailable(code, message))

/**
 * Hosts the Compose demo in a `UIViewController` for the SwiftUI app.
 *
 * @param appGroupIdentifier App Group holding the encrypted wallet database, shared with the
 * document-provider extension.
 * @param keychainAccessGroup Build-expanded shared Keychain access group. Without it the wallet's
 * signing key lands in a group the extension cannot read, so the extension would see the credential
 * and then fail to sign for it.
 * @param nfcHostPlatformAdapter Swift-owned Core NFC adapter retained by the wallet for the
 * proximity-session lifetime.
 * @param systemPresentationActive Observes the same adapter's actual Core NFC modal lifetime.
 * @param requestNfcPresentment Opens the same adapter's system sheet after an explicit NFC choice;
 * preparation alone does not request the sheet. Errors arrive through the SDK session state.
 * @param onDigitalCredentialRegistryChanged Called from Kotlin whenever the wallet's credential set
 * changed and its desired Apple registration state was re-published. The host reconciles Apple's
 * `IdentityDocumentProviderRegistrationStore` here; the wallet cannot, since only the app process may
 * call `IdentityDocumentServices`, and Apple's `performRegistrationUpdates()` runs only periodically.
 * Without it an issued or deleted credential reaches the platform no earlier than the next foreground
 * transition. Not a suspending callback: Kotlin/Native cannot export a suspending function type to
 * Swift, and the host has nothing to report back anyway - the credential change is committed before
 * this runs, so the host starts its own task and the wallet does not wait for Apple's store.
 * @throws IllegalArgumentException When [appGroupIdentifier] or [keychainAccessGroup] is empty. This
 * demo ships a document-provider extension, so falling back to process-local storage would produce a
 * wallet that looks healthy and is invisible to the extension - a failure that otherwise only appears
 * during a presentation on a device. A build that genuinely has no App Group capability has to fail
 * here instead.
 */
fun walletDemoViewController(
    appGroupIdentifier: String,
    keychainAccessGroup: String,
    nfcHostPlatformAdapter: NfcHostPlatformAdapter,
    systemPresentationActive: () -> Boolean,
    requestNfcPresentment: () -> Unit,
    onDigitalCredentialRegistryChanged: () -> Unit,
    walletId: String = "default",
    transactionDataProfilesUrl: String = "",
    developmentHttpOrigin: String? = null,
    signingProtectionMode: String = "optional",
    onBackgroundStatusEnrollmentChanged: (String?) -> Unit,
    onCredentialStatusNoticesCleared: () -> Unit,
    backgroundStatusSchedulingAvailable: () -> Boolean,
    walletProviderDisplayName: String = "",
    walletProviderBaseUrl: String = "",
    walletProviderServicePath: String = "",
    loadWalletProviderSession: (String) -> String?,
    saveWalletProviderSession: (String, String?) -> Boolean,
): UIViewController {
    installWalletImageLoader()
    val parsedSigningProtectionMode = WalletDemoSigningProtectionMode.parse(signingProtectionMode)
    val config = DemoWalletConfig(
        historyTestCaPem = if (kotlin.native.Platform.isDebugBinary)
            platform.Foundation.NSProcessInfo.processInfo.environment["WALLET_HISTORY_TEST_CA_PEM"] as? String else null,
        migrationProfilesJson = platform.Foundation.NSProcessInfo.processInfo.environment["WALLET_MIGRATION_PROFILES"] as? String,
        walletId = walletId,
        walletProviderDisplayName = walletProviderDisplayName,
        walletProviderBaseUrl = walletProviderBaseUrl,
        walletProviderServicePath = walletProviderServicePath,
        transactionDataProfilesUrl = transactionDataProfilesUrl,
        developmentHttpOrigins = setOfNotNull(developmentHttpOrigin),
        signingProtectionMode = parsedSigningProtectionMode,
    )
    require(appGroupIdentifier.isNotEmpty()) {
        "This demo ships a document-provider extension and requires an App Group"
    }
    require(keychainAccessGroup.isNotEmpty()) {
        "This demo ships a document-provider extension and requires a shared Keychain access group"
    }
    val crossProcessAccess = WalletAppGroupAccess(
        appGroupIdentifier = appGroupIdentifier,
        keychainAccessGroup = keychainAccessGroup,
    )
    val providerPreferences = createIosDemoWalletProviderPreferences(config, loadWalletProviderSession, saveWalletProviderSession)
    val wallet = createIosDemoWallet(
        config = config,
        crossProcessAccess = crossProcessAccess,
        nfcHostPlatformAdapter = nfcHostPlatformAdapter,
        onDigitalCredentialRegistryChanged = { onDigitalCredentialRegistryChanged() },
        providerPreferences = providerPreferences,
    )
    val sharingSettings = createIosDemoSharingSettingsStore(appGroupIdentifier)
    iosProximityController?.dismiss()
    iosControllerScope?.cancel()
    val controllerScope = wallet.sessionScope(CoroutineScope(SupervisorJob() + Dispatchers.Main))
    iosControllerScope = controllerScope

    val readerTrustSettingsController = DemoReaderTrustSettingsController(
        createIosDemoReaderTrustSettingsStore(appGroupIdentifier),
        scope = controllerScope,
    )
    val proximityController = WalletDemoProximityController(
        wallet = wallet,
        profileProvider = sharingSettings::proximityTransportProfile,
        approvalModeProvider = sharingSettings::proximityApprovalMode,
        readerTrustSettingsProvider = readerTrustSettingsController::sessionSnapshot,
        systemPresentationActive = systemPresentationActive,
        requestNfcPresentment = requestNfcPresentment,
        scope = controllerScope,
    )
    val controller = WalletDemoController(
        wallet = wallet,
        pinStore = createIosDemoPinStore(config.walletId),
        biometricAuthenticator = createIosDemoBiometricAuthenticator(),
        signingProtectionMode = parsedSigningProtectionMode,
        signingProtectionStore = createIosDemoSigningProtectionStore(config.walletId),
        sharingSettings = sharingSettings,
        reconcileBackgroundStatusSchedule = { binding ->
            withContext(Dispatchers.Main.immediate) {
                onBackgroundStatusEnrollmentChanged(binding)
            }
        },
        initialForeground = false,
        clearStatusNotification = { controllerScope.launch(Dispatchers.Main) { onCredentialStatusNoticesCleared() } },
        scope = controllerScope,
        canOpenExternalRequest = { !proximityController.state.value.active },
        walletProviderPreferences = providerPreferences,
    )
    controller.setBackgroundStatusSchedulingAvailable(backgroundStatusSchedulingAvailable())
    iosController = controller
    iosProximityController = proximityController
    pendingDeepLink?.let(controller::handleDeepLink)
    pendingDeepLink = null
    if (pendingCredentialStatusHome) {
        pendingCredentialStatusHome = false
        controller.handleCredentialStatusNotification()
    }
    if (appForegrounded) controller.handleApplicationForegrounded()
    return ComposeUIViewController {
        DisposableEffect(controller) {
            onDispose {
                if (iosController === controller) {
                    proximityController.dismiss()
                    controllerScope.cancel()
                    iosProximityController = null
                    iosController = null
                    iosControllerScope = null
                }
            }
        }
        WalletDemoHost(controller, proximityController, readerTrustSettingsController,
            migrationWallet = wallet::migrationWallet, historyWalletId = config.walletId)
    }
}

fun handleWalletDemoDeepLink(url: String) {
    val controller = iosController
    if (controller == null) {
        pendingDeepLink = url
    } else {
        controller.handleDeepLink(url)
    }
}

fun handleWalletDemoApplicationForegrounded() {
    appForegrounded = true
    iosController?.handleApplicationForegrounded()
}

fun handleWalletDemoApplicationBackgrounded() {
    appForegrounded = false
    iosController?.handleApplicationBackgrounded()
}


fun handleWalletDemoBackgroundStatusCompleted() {
    iosController?.invalidateBackgroundStatusSnapshot()
}

fun handleWalletDemoCredentialStatusNotification() {
    val controller = iosController
    if (controller == null) pendingCredentialStatusHome = true else controller.handleCredentialStatusNotification()
}

fun setWalletDemoBackgroundStatusSchedulingAvailable(available: Boolean) {
    iosController?.setBackgroundStatusSchedulingAvailable(available)
}

/** Swift owns a single cancellable SDK operation. No Compose controller is constructed here. */
class ComposeBackgroundStatusRun internal constructor(private val job: Job) {
    fun cancel() { job.cancel() }
}

enum class ComposeBackgroundStatusOutcome { FINISHED, FINISHED_WITH_NOTICE, DEFERRED, INELIGIBLE }

fun startWalletDemoBackgroundStatus(
    binding: String,
    appGroupIdentifier: String,
    keychainAccessGroup: String,
    onFinished: (ComposeBackgroundStatusOutcome) -> Unit,
): ComposeBackgroundStatusRun = ComposeBackgroundStatusRun(CoroutineScope(Dispatchers.Main).launch {
    var outcome = ComposeBackgroundStatusOutcome.DEFERRED
    try {
        outcome = when (val result = refreshDueStatusesForExistingWallet(
            binding, WalletAppGroupAccess(appGroupIdentifier, keychainAccessGroup),
        )) {
            is CredentialStatusMaintenanceResult.Finished -> if (result.hasNewNotice) ComposeBackgroundStatusOutcome.FINISHED_WITH_NOTICE
                else ComposeBackgroundStatusOutcome.FINISHED
            CredentialStatusMaintenanceResult.Deferred -> ComposeBackgroundStatusOutcome.DEFERRED
            CredentialStatusMaintenanceResult.Ineligible -> ComposeBackgroundStatusOutcome.INELIGIBLE
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Scheduler success and issuer observations are distinct. Report a failed delivery without wallet data.
    } finally {
        onFinished(outcome)
    }
})
