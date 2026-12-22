package id.walt.walletdemo.compose.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import id.walt.walletdemo.compose.ui.components.ReviewScaffold
import id.walt.walletdemo.compose.ui.components.WalletAction
import id.walt.walletdemo.compose.ui.components.WalletActions
import id.walt.walletdemo.compose.ui.components.WalletScreenHeader
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/** The origin comes from Credential Manager. The request itself could not be authenticated. */
@Composable
fun WalletProviderRequestErrorScreen(
    origin: String,
    enabled: Boolean,
    onNotifyVerifier: () -> Unit,
    onDismiss: () -> Unit,
    onBackAtRoot: () -> Unit,
) {
    WalletReviewHost(dismissEnabled = enabled, onDismiss = onBackAtRoot) {
        ReviewScaffold(
            fillViewport = false,
            header = { WalletScreenHeader(stringResource(Res.string.share_unsigned)) },
            actions = {
                WalletActions(
                    primary = WalletAction(stringResource(Res.string.share_notify), onNotifyVerifier, enabled,
                        WalletUiTestTags.PresentationErrorNotifyButton),
                    secondary = WalletAction(stringResource(Res.string.share_dismiss), onDismiss, enabled,
                        WalletUiTestTags.PresentationErrorDismissButton),
                )
            },
        ) {
            Text(origin)
            Text(stringResource(Res.string.share_invalid_request_notice))
            Text(stringResource(Res.string.share_error_link))
        }
    }
}
