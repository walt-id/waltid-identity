package id.walt.walletdemo.compose.ui.components

import androidx.compose.runtime.Composable
import id.walt.walletdemo.compose.ui.resources.Res
import id.walt.walletdemo.compose.ui.resources.issuance_approve_signing
import org.jetbrains.compose.resources.stringResource
import id.walt.walletdemo.compose.ui.WalletUiTestTags

@Composable
internal fun OfferReviewActions(
    requiresIssuerAuthentication: Boolean,
    acceptEnabled: Boolean,
    reviewEnabled: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    awaitingSigning: Boolean = false,
) {
    val primaryLabel = when {
        awaitingSigning -> stringResource(Res.string.issuance_approve_signing)
        requiresIssuerAuthentication -> "Continue to sign in"
        else -> "Accept"
    }
    WalletActions(
        primary = WalletAction(primaryLabel, onAccept,
            acceptEnabled, WalletUiTestTags.OfferAcceptButton),
        secondary = WalletAction("Decline", onDecline, reviewEnabled, WalletUiTestTags.OfferDeclineButton),
    )
}
