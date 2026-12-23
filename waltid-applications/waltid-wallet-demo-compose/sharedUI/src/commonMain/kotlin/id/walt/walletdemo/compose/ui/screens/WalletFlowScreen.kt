package id.walt.walletdemo.compose.ui.screens

import id.walt.walletdemo.compose.ui.components.WalletHeaderButton
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.components.WalletScreenHeader
import id.walt.walletdemo.compose.ui.components.WalletReviewNavigationHost
import id.walt.walletdemo.compose.ui.resources.Res
import id.walt.walletdemo.compose.ui.resources.share_close
import org.jetbrains.compose.resources.stringResource

/** Shared request page for scanned links, external links and pending issuance recovery. */
@Composable
internal fun WalletFlowScreen(
    controller: WalletDemoController,
    state: WalletDemoUiState,
    onClose: () -> Unit,
) {
    WalletReviewNavigationHost(
        requestKey = "${state.selectedTab}:${state.receiveNavigationResetKey}:${state.presentationNavigationResetKey}",
        offer = state.offerPreview,
        savedCredentials = state.receivedCredentials(),
        credentialRevision = (state.session as? WalletSessionState.Ready)?.credentialRevision ?: 0,
        loadCredential = controller::credentialDetails,
        enabled = !state.isBusy,
        onClose = onClose.takeIf { state.canDismissExternalFlow },
        header = {
            WalletScreenHeader(if (state.selectedTab == WalletDemoTab.Receive) "Receive credentials" else "Share credentials",
                titleTag = "wallet.external.title") {
                WalletHeaderButton(onClick = onClose, enabled = state.canDismissExternalFlow,
                    modifier = Modifier.testTag("wallet.external.close")) {
                    val replying = state.presentationPreview != null || state.presentationError != null
                    Icon(Icons.Default.Close, if (replying) stringResource(Res.string.share_close) else "Close request")
                }
            }
        },
    ) {
        Column(Modifier.fillMaxWidth().testTag("wallet.external.flow")) {
            if (state.externalFlow is WalletExternalFlow.UnavailableCallback) {
                Text("The original receiving session is no longer available. Check your wallet before starting again.",
                    Modifier.padding(20.dp).testTag("wallet.external.unavailable"))
            } else WalletFlowContent(controller, state, onDone = onClose,
                modifier = Modifier.weight(1f, fill = false))
        }
    }
}
