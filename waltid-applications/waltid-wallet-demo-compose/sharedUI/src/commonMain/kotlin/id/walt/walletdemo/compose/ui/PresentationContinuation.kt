package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalUriHandler

@Composable
internal fun OpenPresentationContinuationUrlEffect(
    url: String,
    deliverBefore: kotlin.time.Instant?,
    onCompleted: () -> Unit,
    onFailed: (String) -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(url, deliverBefore) {
        if (deliveryExpired(deliverBefore, onFailed)) return@LaunchedEffect
        runCatching { uriHandler.openUri(url) }
            .onSuccess { onCompleted() }
            .onFailure { onFailed("No application can open the verifier response") }
    }
}

internal fun deliveryExpired(deadline: kotlin.time.Instant?, onFailed: (String) -> Unit): Boolean {
    if (deadline == null || kotlin.time.Clock.System.now() < deadline) return false
    onFailed("The presentation expired. Request a new presentation.")
    return true
}

@Composable
internal expect fun PlatformFormPostEffect(
    html: String,
    deliverBefore: kotlin.time.Instant?,
    onCompleted: () -> Unit,
    onFailed: (String) -> Unit,
)
