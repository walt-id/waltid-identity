@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import platform.UIKit.*

@Composable
internal actual fun rememberReceiptShare(): (String, onCancel: () -> Unit) -> Unit = { jws, cancelled ->
    var host = UIApplication.sharedApplication.keyWindow?.rootViewController
    while (host?.presentedViewController != null) host = host.presentedViewController
    val presenter = requireNotNull(host)
    val sheet = UIActivityViewController(listOf(jws), null)
    sheet.popoverPresentationController?.sourceView = presenter.view
    sheet.completionWithItemsHandler = { _, completed, _, error -> if (!completed && error == null) cancelled() }
    presenter.presentViewController(sheet, animated = true, completion = null)
}
