package id.walt.walletdemo.compose.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import id.walt.walletdemo.compose.logic.WalletDemoPresentationError
import id.walt.walletdemo.compose.logic.toSharingRequest
import id.walt.walletdemo.compose.ui.WalletUiTestTags
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun PresentationErrorSection(
    error: WalletDemoPresentationError,
    enabled: Boolean,
    onNotifyVerifier: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag(WalletUiTestTags.PresentationError),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "This request cannot be completed",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            SharingRequestSections(error.toSharingRequest(), reportingError = true)
            Text(error.message, style = MaterialTheme.typography.bodyMedium)
            Text(
                "OpenID4VP error: ${error.errorCode}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(Res.string.share_notify_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            WalletActions(
                primary = WalletAction(stringResource(Res.string.share_notify), onNotifyVerifier, enabled,
                    WalletUiTestTags.PresentationErrorNotifyButton),
                secondary = WalletAction(stringResource(Res.string.share_dismiss), onDismiss, enabled,
                    WalletUiTestTags.PresentationErrorDismissButton),
            )
        }
    }
}
