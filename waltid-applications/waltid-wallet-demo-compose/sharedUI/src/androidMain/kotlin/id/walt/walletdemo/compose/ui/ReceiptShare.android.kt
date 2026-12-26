package id.walt.walletdemo.compose.ui

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

@Composable
internal actual fun rememberReceiptShare(): (String, onCancel: () -> Unit, onFailure: () -> Unit) -> Unit {
    val context = LocalContext.current
    return { jws, _, _ ->
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, jws)
        context.startActivity(Intent.createChooser(send, "Share signed receipt"))
    }
}
