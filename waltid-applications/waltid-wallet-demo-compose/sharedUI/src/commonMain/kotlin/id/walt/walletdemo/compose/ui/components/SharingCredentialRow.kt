package id.walt.walletdemo.compose.ui.components

import id.walt.walletdemo.compose.ui.resources.Res
import id.walt.walletdemo.compose.ui.resources.transaction_authorizer
import org.jetbrains.compose.resources.stringResource
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.WalletUiTestTags

@Composable
internal fun SharingCredentialRow(
    information: SharingCredentialInformation,
    selectedCredentialOptions: Set<WalletDemoPresentationCredentialSelection>,
    enabled: Boolean,
    readOnly: Boolean,
    onToggleCredential: (WalletDemoPresentationCredentialSelection) -> Unit,
    authorizesPayment: Boolean,
    hasAlternatives: Boolean = false,
) {
    val option = information.option
    val summary = information.summary
    val extra = information.additionalInformationLabels
    Column {
        ReviewCredentialChoice(
            selected = option.selection in selectedCredentialOptions,
            multiple = option.multiple || !hasAlternatives,
            enabled = enabled,
            readOnly = readOnly,
            hint = extra.takeIf { it.isNotEmpty() }?.let {
                "Also shares ${it.take(2).joinToString()}" + if (it.size > 2) " and ${it.size - 2} more" else ""
            },
            modifier = Modifier.testTag(WalletUiTestTags.presentationCredentialToggle(option.selection.id)),
            onSelect = {
                if (option.multiple || !hasAlternatives || option.selection !in selectedCredentialOptions) onToggleCredential(option.selection)
            },
        ) {
            val row = Modifier.testTag(WalletUiTestTags.presentationCredential(option.selection.id))
            Column(row) {
                CredentialSummaryRow(summary.toCardArt(), summary.issuer)
                if (authorizesPayment) Text(stringResource(Res.string.transaction_authorizer), style = MaterialTheme.typography.labelMedium)
            }
        }
        CredentialStatusSection(option.credentialId, compact = true)
    }
}
