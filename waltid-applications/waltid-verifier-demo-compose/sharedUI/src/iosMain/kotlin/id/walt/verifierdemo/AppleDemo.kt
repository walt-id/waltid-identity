@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package id.walt.verifierdemo

import androidx.compose.runtime.*
import androidx.compose.ui.window.ComposeUIViewController
import id.walt.verifier.mobile.*
import kotlinx.coroutines.CompletableDeferred
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIViewController

interface DemoAppleHost {
    fun requestBluetooth(onDecision: () -> Unit)
    fun cancelBluetoothRequest()
    fun publicKeyPem(): String?
    fun sign(payload: ByteArray): ByteArray?
}

internal suspend fun DemoAppleHost.awaitBluetoothDecision() {
    val decision = CompletableDeferred<Unit>()
    try {
        requestBluetooth { decision.complete(Unit) }
        decision.await()
    } finally {
        cancelBluetoothRequest()
    }
}

fun verifierDemo(host: DemoAppleHost, demoRoot: String?): UIViewController = ComposeUIViewController {
    var requested by remember { mutableStateOf<Engagement?>(null) }
    val key = remember(host) {
        object : ReaderKey {
            override fun publicKeyPem() = requireNotNull(host.publicKeyPem())
            override fun identity(chain: List<ByteArray>) =
                ReaderIdentity(chain) { bytes -> requireNotNull(host.sign(bytes)) }
        }
    }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    Demo(
        verifier = {
            host.awaitBluetoothDecision()
            createVerifier()
        },
        readerKey = key,
        demoRoot = demoRoot,
        requestPermissions = { method, _, _ -> requested = method },
        permissionResult = requested,
        consumePermission = { requested = null },
        permissionError = null,
        openSettings = { uriHandler.openUri("app-settings:") },
    ) { cancel ->
        val current by rememberUpdatedState(cancel)
        DisposableEffect(Unit) {
            val center = NSNotificationCenter.defaultCenter
            val token = center.addObserverForName(
                UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue,
            ) {
                requested = null
                current()
            }
            onDispose { center.removeObserver(token) }
        }
    }
}
