package id.walt.walletdemo.compose.ui.screens

import id.walt.walletdemo.compose.ui.components.WalletHeaderButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import id.walt.walletdemo.compose.ui.resources.Res
import id.walt.walletdemo.compose.ui.resources.settings_history
import org.jetbrains.compose.resources.painterResource
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import id.walt.walletdemo.compose.logic.WalletDemoUiState
import id.walt.walletdemo.compose.ui.LocalWalletDemoBranding
import id.walt.walletdemo.compose.ui.WalletUiTestTags
import id.walt.walletdemo.compose.ui.components.WalletIcon
import id.walt.walletdemo.compose.ui.components.WalletSymbol
import id.walt.walletdemo.compose.ui.components.CredentialDetailsCloseButton
import id.walt.walletdemo.compose.ui.components.CredentialDetailsOverflowMenu
import id.walt.walletdemo.compose.ui.components.WalletScreenHeader

@Composable
internal fun WalletHeader(
    state: WalletDemoUiState,
    onSettings: (() -> Unit)?,
    onScan: (() -> Unit)? = null,
    onShareNearby: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    title: String? = null,
    onHistory: (() -> Unit)? = null,
    onReturnToHistoryClock: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WalletScreenHeader(
            title = title ?: LocalWalletDemoBranding.current.appTitle,
            titleTag = WalletUiTestTags.AppTitle,
            leading = onBack?.let { back ->
                {
                    WalletHeaderButton(onClick = back, modifier = Modifier.testTag(WalletUiTestTags.FlowBack)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to wallet")
                    }
                }
            },
        ) {
            onShareNearby?.let { nearby ->
                WalletHeaderButton(onClick = nearby, modifier = Modifier.testTag(WalletUiTestTags.ProximityStartButton)) {
                    WalletIcon(WalletSymbol.Nearby, "Share nearby")
                }
            }
            onScan?.let { scan ->
                WalletHeaderButton(onClick = scan, modifier = Modifier.testTag(WalletUiTestTags.ScanButton)) {
                    WalletIcon(WalletSymbol.Scan, "Scan or paste a link")
                }
            }
            onHistory?.let { open ->
                val clock = remember { FocusRequester() }
                WalletHeaderButton(open, Modifier.focusRequester(clock).testTag("wallet.transactionHistory").semantics { contentDescription = "Transaction history" }) {
                    Icon(painterResource(Res.drawable.settings_history), contentDescription = null)
                }
                LaunchedEffect(onReturnToHistoryClock != null) {
                    if (onReturnToHistoryClock != null) { clock.requestFocus(); onReturnToHistoryClock() }
                }
            }
            onSettings?.let { settings ->
                WalletHeaderButton(onClick = settings, modifier = Modifier.testTag(WalletUiTestTags.SettingsButton)) {
                    Icon(Icons.Filled.Settings, "Settings")
                }
            }
            onClose?.let { close ->
                WalletHeaderButton(onClick = close, modifier = Modifier.testTag(WalletUiTestTags.FlowBack)) {
                    WalletIcon(WalletSymbol.Decline, "Close request")
                }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.warning?.let { warning -> WarningCard(warning) }
        }
    }
}

internal data class CredentialDetailsChrome(
    val onClose: () -> Unit,
    val onCopy: (() -> Unit)?,
    val onDelete: (() -> Unit)?,
    val title: String? = null,
    val onBack: (() -> Unit)? = null,
)

@Composable
internal fun CredentialDetailsTopBar(chrome: CredentialDetailsChrome) {
    WalletScreenHeader(title = chrome.title, leading = chrome.onBack?.let { back ->
        {
            WalletHeaderButton(back, Modifier.testTag("wallet-detail-back")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
            }
        }
    }) {
        CredentialDetailsOverflowMenu(
            onCopy = chrome.onCopy,
            onDelete = chrome.onDelete,
        )
        CredentialDetailsCloseButton(onClose = chrome.onClose)
    }
}

@Composable
private fun WarningCard(message: String) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
    ) {
        Text(
            text = message,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
