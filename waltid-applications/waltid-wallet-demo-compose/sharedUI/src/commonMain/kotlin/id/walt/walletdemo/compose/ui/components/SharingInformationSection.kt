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
    reader: Boolean,
    onToggleDisclosure: (WalletDemoPresentationDisclosureSelection) -> Unit,
) {
    val intents = groups.flatMap { it.fields }.filter { it.included }.mapNotNull { it.retention }.toSet()
    val mixedFormats = groups.any { group -> group.options.any { it.format != "mso_mdoc" } }
    WalletSection(title = "Information to share", subtitle = intents.summary(reader, mixedFormats), modifier = Modifier.testTag("review-information-to-share")) {
        if (groups.isEmpty()) Text("Select a credential to see what will be shared.",
            modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
        groups.forEachIndexed { index, group ->
            if (index > 0) MetadataRowDivider()
            SharingInformationContent(group, disclosures, enabled, readOnly, groups.size > 1, intents.size > 1, onToggleDisclosure)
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
    mixedRetention: Boolean,
    onToggleDisclosure: (WalletDemoPresentationDisclosureSelection) -> Unit,
) {
    ReviewInformationGroup(group.summary.title.takeIf { showCredentialTitle }) {
        if (group.fields.isEmpty()) Text("No additional information to share.", style = MaterialTheme.typography.bodySmall)
        val namespaces = group.fields.groupBy { field -> field.item.pathComponents.firstOrNull().takeIf { field.retention != null } }
        namespaces.forEach { (namespace, fields) ->
            if (namespaces.size > 1 && namespace != null) Text(namespace, style = MaterialTheme.typography.titleSmall)
            fields.forEachIndexed { index, field ->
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
                        val role = when {
                            !field.included -> "Not shared"
                            field.alwaysIncluded -> "Always shared"
                            field.optionalSelections.isNotEmpty() -> "Shared"
                            else -> "Required"
                        }
                        val retention = field.retention?.takeIf { mixedRetention && field.included }?.suffix()
                        Text(listOfNotNull(role, retention).joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
