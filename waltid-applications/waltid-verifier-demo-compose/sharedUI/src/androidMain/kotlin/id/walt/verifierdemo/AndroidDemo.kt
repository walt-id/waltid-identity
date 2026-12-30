package id.walt.verifierdemo

import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.Manifest
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import id.walt.verifier.mobile.*
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

private object AndroidReaderKey : ReaderKey {
    private const val alias = "verifier-demo-reader"
    private val store by lazy {
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            if (!containsAlias(alias)) {
                KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
                    initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256).build())
                    generateKeyPair()
                }
            }
        }
    }

    override fun publicKeyPem(): String {
        val spki = Base64.getMimeEncoder(64, byteArrayOf(10)).encodeToString(store.getCertificate(alias).publicKey.encoded)
        return "-----BEGIN PUBLIC KEY-----\n$spki\n-----END PUBLIC KEY-----"
    }

    override fun identity(chain: List<ByteArray>) =
        androidReaderIdentity(chain, store.getKey(alias, null) as PrivateKey)
}

@Composable
fun VerifierDemo(activity: ComponentActivity) {
    var pending by remember { mutableStateOf<Engagement?>(null) }
    var granted by remember { mutableStateOf<Engagement?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var requested by remember { mutableStateOf(emptyList<String>()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (pending != null && requested.all { activity.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) granted = pending
        else error = "Allow nearby devices or location in Settings, then retry."
        pending = null
    }
    Demo(
        verifier = { createVerifier(activity) },
        readerKey = AndroidReaderKey,
        demoRoot = remember(activity) {
            listOf(
                "oss-issuer2-test-iaca.pem", "issuer2-demo-mdl-root-ca.pem",
                "portal2-demo-iacas.pem", "sandbox-test-ca.pem",
            ).joinToString("\n") { name ->
                activity.assets.open(name).bufferedReader().use { it.readText() }
            }
        },
        requestPermissions = { method, central, peripheral ->
            error = null
            pending = method
            val permissions = buildList {
                if (Build.VERSION.SDK_INT >= 31) {
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                    if (central) add(Manifest.permission.BLUETOOTH_SCAN)
                    if (peripheral) add(Manifest.permission.BLUETOOTH_ADVERTISE)
                } else if (central) add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            requested = permissions
            if (permissions.isEmpty()) {
                pending = null
                granted = method
            } else permission.launch(permissions.toTypedArray())
        },
        permissionResult = granted,
        consumePermission = { granted = null },
        permissionError = error,
        openSettings = {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)))
        },
        handleBack = { enabled, back -> BackHandler(enabled, back) },
    ) { cancel ->
        val current by rememberUpdatedState(cancel)
        DisposableEffect(activity) {
            val observer = object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) = current()
            }
            activity.lifecycle.addObserver(observer)
            onDispose { activity.lifecycle.removeObserver(observer) }
        }
    }
}
