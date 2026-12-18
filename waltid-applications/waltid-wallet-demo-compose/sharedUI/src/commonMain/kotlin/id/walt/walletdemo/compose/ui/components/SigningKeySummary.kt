package id.walt.walletdemo.compose.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import id.walt.walletdemo.compose.logic.WalletDemoKeySetupStep
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.stringResource

internal val WalletDemoKeySetupStep.title
    @Composable get() = stringResource(when (this) {
        WalletDemoKeySetupStep.Recovery -> Res.string.setup_key_recovery
        WalletDemoKeySetupStep.Storage -> Res.string.setup_storage
        WalletDemoKeySetupStep.Approval -> Res.string.setup_approval
    })

/** The same facts appear before creation and in Settings; only a draft configuration is editable. */
@Composable
internal fun SigningKeySummary(
    recovery: String,
    storage: String,
    approval: String,
    enabled: Boolean = true,
    onEdit: ((WalletDemoKeySetupStep) -> Unit)? = null,
) {
    val rows = listOf(
        WalletDemoKeySetupStep.Recovery to recovery,
        WalletDemoKeySetupStep.Storage to storage,
        WalletDemoKeySetupStep.Approval to approval,
    )
    rows.forEachIndexed { index, (step, value) ->
        val title = if (onEdit == null && step == WalletDemoKeySetupStep.Recovery)
            stringResource(Res.string.setup_recovery) else step.title
        if (index > 0) SettingsDivider()
        if (onEdit == null) SettingsDetailRow(title, value)
        else WalletNavigationRow(title, onClick = { onEdit(step) }, summary = value,
            modifier = Modifier.testTag("wallet.keySetupEdit.${step.name}"), enabled = enabled)
    }
}
