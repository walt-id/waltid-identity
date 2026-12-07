package id.walt.wallet2.mobile.digitalcredentials

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import androidx.credentials.provider.CallingAppInfo
import id.waltid.openid4vp.wallet.DcApiWallet
import java.security.MessageDigest

/** Authenticate the direct result recipient before parsing any caller-controlled provider extras. */
internal fun Activity.credentialIntent(action: String, trustedBrokers: Map<String, Set<String>>): Intent {
    val launch = intent
    val broker = callingPackage ?: throw SecurityException("A direct Credential Manager request is required")
    if (launch.action != action || launch.flags and Intent.FLAG_ACTIVITY_FORWARD_RESULT != 0) {
        throw SecurityException("Unexpected or forwarded credential request")
    }
    // Before API 37 launch identity is optional even for a direct startActivityForResult.
    // The result recipient remains available and forwarding is rejected on every API.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val source = launchedFromPackage
        if ((source != null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) && source != broker) {
            throw SecurityException("Credential request source differs from the result recipient")
        }
    }
    val trusted = trustedBrokers[broker].orEmpty().any { fingerprint ->
        val digest = fingerprint.replace(":", "").hexToByteArray()
        digest.size == 32 && packageManager.hasSigningCertificate(broker, digest, PackageManager.CERT_INPUT_SHA256)
    }
    if (!trusted) throw SecurityException("Untrusted Credential Manager broker")
    return launch
}

/** Only meaningful inside a broker-authenticated request. Browser delegation has its own policy. */
internal fun CallingAppInfo.verifiedOrigin(privilegedAppsJson: String): String {
    val origin = getOrigin(privilegedAppsJson)
    if (isOriginPopulated()) require(!origin.isNullOrBlank()) { "Untrusted privileged caller" }
    return DcApiWallet.canonicalizePlatformOrigin(origin ?: nativeAppOrigin(
        requireNotNull(signingInfoCompat.signingCertificateHistory.firstOrNull()) {
            "Calling application has no signing certificate"
        }.toByteArray()
    ))
}

internal fun nativeAppOrigin(signingCertificate: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(signingCertificate)
    return "android:apk-key-hash:${Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)}"
}
