@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import platform.UIKit.*

@Composable
internal actual fun rememberReceiptShare(): (String, onCancel: () -> Unit, onFailure: () -> Unit) -> Unit = { jws, cancelled, failed ->
    var host = UIApplication.sharedApplication.keyWindow?.rootViewController
    while (host?.presentedViewController != null) host = host.presentedViewController
    val presenter = requireNotNull(host?.takeIf { it.view.window != null && !it.isBeingDismissed() })
    val sheet = UIActivityViewController(listOf(jws), null)
    sheet.popoverPresentationController?.sourceView = presenter.view
    sheet.completionWithItemsHandler = { _, completed, _, error ->
        if (error != null) failed() else if (!completed) cancelled()
    }
    presenter.presentViewController(sheet, animated = true, completion = null)
    check(sheet.presentingViewController != null)
}
