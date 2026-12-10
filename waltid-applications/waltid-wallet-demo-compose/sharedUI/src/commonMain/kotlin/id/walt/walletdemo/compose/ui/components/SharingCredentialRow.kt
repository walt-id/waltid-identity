package id.walt.walletdemo.compose.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.WalletUiTestTags

@Composable
internal fun SharingCredentialRow(
    information: SharingCredentialInformation,
    selectedCredentialOptions: Set<WalletDemoPresentationCredentialSelection>,
    enabled: Boolean,
    readOnly: Boolean,
    onToggleCredential: (WalletDemoPresentationCredentialSelection) -> Unit,
    isHeading: Boolean,
    hasAlternatives: Boolean = false,
    showAdditionalInformationHint: Boolean = true,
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
            hint = extra.takeIf { showAdditionalInformationHint && it.isNotEmpty() }?.let {
                "Also shares ${it.take(2).joinToString()}" + if (it.size > 2) " and ${it.size - 2} more" else ""
            },
            modifier = Modifier.testTag(WalletUiTestTags.presentationCredentialToggle(option.selection.id)),
            onSelect = {
                if (option.multiple || !hasAlternatives || option.selection !in selectedCredentialOptions) onToggleCredential(option.selection)
            },
        ) {
            val row = Modifier.testTag(WalletUiTestTags.presentationCredential(option.selection.id))
            CredentialSummaryRow(summary.toCardArt(), summary.issuer,
                if (isHeading) row.semantics(mergeDescendants = true) { heading() } else row)
        }
        CredentialStatusSection(option.credentialId, compact = true)
    }
}
