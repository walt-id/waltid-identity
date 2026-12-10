package id.walt.walletdemo.compose.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.WalletUiTestTags

@Composable
internal fun SharingInformationSection(
    groups: List<SharingInformationGroup>,
    disclosures: Set<WalletDemoPresentationDisclosureSelection>,
    enabled: Boolean,
    readOnly: Boolean,
    showCredentialTitle: Boolean,
    onToggleDisclosure: (WalletDemoPresentationDisclosureSelection) -> Unit,
) {
    WalletSection(title = "Information to share", modifier = Modifier.testTag("review-information-to-share")) {
        if (groups.isEmpty()) Text("Select a credential to see what will be shared.",
            modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
        groups.forEachIndexed { index, group ->
            if (index > 0) MetadataRowDivider()
            SharingInformationContent(group, disclosures, enabled, readOnly, showCredentialTitle, onToggleDisclosure)
        }
    }
}

@Composable
private fun SharingInformationContent(
    group: SharingInformationGroup,
    disclosures: Set<WalletDemoPresentationDisclosureSelection>,
    enabled: Boolean,
    readOnly: Boolean,
    showCredentialTitle: Boolean,
    onToggleDisclosure: (WalletDemoPresentationDisclosureSelection) -> Unit,
) {
    ReviewInformationGroup(group.summary.title.takeIf { showCredentialTitle }) {
        if (group.fields.isEmpty()) Text("No additional information to share.", style = MaterialTheme.typography.bodySmall)
        val commonIntent = group.fields.filter { it.included }.map { it.retention }.distinct().singleOrNull()
        commonIntent?.let { Text(it.label(), style = MaterialTheme.typography.bodyMedium) }
        group.fields.forEachIndexed { index, field ->
            if (index > 0) MetadataRowDivider()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.testTag(WalletUiTestTags.presentationDisclosure(field.selections.sortedBy { it.id }.first().id))) {
                if (field.optionalSelections.isNotEmpty() && !readOnly) {
                    Checkbox(field.included, enabled = enabled, onCheckedChange = { include ->
                        field.optionalSelections.filter { (it in disclosures) != include }.forEach(onToggleDisclosure)
                    }, modifier = Modifier.testTag(WalletUiTestTags.presentationDisclosureToggle(field.optionalSelections.sortedBy { it.id }.first().id)))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ClaimValueRow(field.item)
                    field.annexCElement?.let { element ->
                        Text(element, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (commonIntent == null && field.included) field.retention?.let {
                        Text(it.label(), style = MaterialTheme.typography.bodySmall)
                    }
                    if (field.alwaysIncluded || field.optionalSelections.isNotEmpty()) Text(
                        when { !field.included -> "Not shared"; field.alwaysIncluded -> "Always included by this credential"; else -> "Optional" },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
