package id.walt.walletdemo.compose.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.WalletUiTestTags
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.stringResource

private class ClaimInteraction(val enabled: Boolean, val readOnly: Boolean,
    val toggle: (WalletDemoPresentationDisclosureSelection) -> Unit, val mixedRetention: Boolean)

@Composable
internal fun RetentionIntent.suffix(): String = stringResource(when (this) {
    RetentionIntent.Keep -> Res.string.share_keep
    RetentionIntent.DoNotKeep -> Res.string.share_no_keep
    RetentionIntent.Unspecified -> Res.string.share_unspecified
})

@Composable
internal fun Set<RetentionIntent>.summary(reader: Boolean, mixedFormats: Boolean = false): String? {
    if (isEmpty()) return null
    val summary = stringResource(when (singleOrNull()) {
        RetentionIntent.Keep -> if (reader) Res.string.reader_keep_fields else Res.string.verifier_keep_fields
        RetentionIntent.DoNotKeep -> if (reader) Res.string.reader_no_keep_fields else Res.string.verifier_no_keep_fields
        RetentionIntent.Unspecified -> Res.string.share_retention_unknown
        null -> if (reader) Res.string.reader_mixed_retention else Res.string.verifier_mixed_retention
    })
    return if (mixedFormats) stringResource(Res.string.share_mdoc_retention, summary) else summary
}

@Composable
internal fun EffectiveSharingInformationSection(
    review: WalletDemoClaimReview,
    enabled: Boolean,
    readOnly: Boolean,
    onToggleDisclosure: (WalletDemoPresentationDisclosureSelection) -> Unit,
    onRetry: () -> Unit,
    reader: Boolean = false,
) {
    val updating = review is WalletDemoClaimReview.Loading
    val visible = when (review) {
        is WalletDemoClaimReview.Ready -> review
        is WalletDemoClaimReview.Loading -> review.previous
        else -> null
    }
    val intents = visible?.groups.orEmpty().flatMap { it.contributions }.flatMap { it.retention }.toSet()
    val mixedFormats = visible?.review?.credentials.orEmpty().any { it.format != "mso_mdoc" }
    WalletSection(title = "Information to share", subtitle = intents.summary(reader, mixedFormats),
        modifier = Modifier.testTag("review-information-to-share")) {
        if (updating) Text(if (visible == null) "Updating information…" else "Updating information… Previous review shown below.", Modifier.padding(16.dp))
        if (review is WalletDemoClaimReview.Failed) Column(Modifier.padding(16.dp)) {
            Text("Couldn't update the information to share.", color = MaterialTheme.colorScheme.error)
            Text(review.message, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onRetry, enabled = enabled) { Text("Try again") }
        }
        // Keep the same composition and original source identities during recomputation.
        // The prior tree is explicitly labelled, controls are disabled, and Share remains blocked.
        if (visible != null) visible.groups.forEach { group -> key(group.credentialId) {
            val singleMdocNamespace = visible.review.credentials.any { it.credentialId == group.credentialId && it.format == "mso_mdoc" } &&
                group.contributions.flatMap { it.nodes }.map { it.path }.distinct().size == 1
            ReviewInformationGroup(group.summary.title.takeIf { visible.groups.size > 1 }) {
                group.contributions.forEachIndexed { index, contribution -> key(contribution.id) {
                    if (group.contributions.size > 1) Text("Selected requirement ${index + 1}", style = MaterialTheme.typography.titleSmall)
                    val interaction = ClaimInteraction(enabled && !updating, readOnly, onToggleDisclosure, intents.size > 1)
                    val detachedChoices = group.choices.filter { it.selection.queryId in contribution.queries }
                        .filterNot { choice -> contribution.nodes.containsChoice(choice.selection) }
                    if (contribution.separatesAlwaysShared) {
                        val ordinary = contribution.nodes.filterNot { it.technical }
                        val always = ordinary.sharingSection(alwaysShared = true)
                        val requested = ordinary.sharingSection(alwaysShared = false)
                        if (always.isNotEmpty()) {
                            SharingCategory("Always shared", "review-always-shared") {
                                EffectiveClaimChildren(always, interaction)
                            }
                        }
                        if (requested.isNotEmpty() || detachedChoices.isNotEmpty()) {
                            SharingCategory("Requested information", "review-requested-information") {
                                detachedChoices.forEach { choice -> key(choice.selection.id) {
                                    ClaimChoice(choice, interaction, showValue = !choice.included)
                                } }
                                EffectiveClaimChildren(requested, interaction)
                            }
                        }
                        EffectiveClaimChildren(contribution.nodes.filter { it.technical }.map { it.withoutSharingReasons() }, interaction)
                    } else {
                        if (contribution.wholeCredential) Text("This credential is shared in full", style = MaterialTheme.typography.bodyMedium)
                        detachedChoices.forEach { choice -> key(choice.selection.id) {
                            ClaimChoice(choice, interaction, showValue = !choice.included)
                        } }
                        val namespace = contribution.nodes.singleOrNull()?.takeIf { singleMdocNamespace && it.kind == SharingClaimNode.Kind.Object }
                        EffectiveClaimChildren(namespace?.children ?: contribution.nodes, interaction)
                    }
                } }
            }
        } }
        visible?.review?.signInIdentity?.let { SignInIdentitySection(it) }
    }
}

@Composable
private fun SharingCategory(title: String, tag: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        MetadataDisclosure(title, initiallyExpanded = true, modifier = Modifier.testTag(tag),
            indicatorColor = MaterialTheme.colorScheme.onSurfaceVariant) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
        }
    }
}

private fun List<SharingClaimNode>.containsChoice(selection: WalletDemoPresentationDisclosureSelection): Boolean =
    any { it.choice?.selection == selection || it.children.containsChoice(selection) }
private fun SharingClaimNode.withoutSharingReasons(): SharingClaimNode =
    copy(reason = null, children = children.map { it.withoutSharingReasons() })

private fun SharingClaimChoice.statusText(): String = forcedReason ?: when {
    selected -> "Shared"
    included -> "Not selected; some information is already shared"
    else -> "Not shared"
}

@Composable
private fun ClaimChoice(choice: SharingClaimChoice, interaction: ClaimInteraction, showValue: Boolean = false, status: String = choice.statusText()) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.testTag(WalletUiTestTags.presentationDisclosure(choice.selection.id))) {
        ClaimChoiceToggle(choice, interaction, status)
        Column(Modifier.weight(1f)) {
            Text(choice.item.label, style = MaterialTheme.typography.titleSmall)
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (showValue && !choice.selected) ClaimValue(choice.item.value, choice.item.path)
        }
    }
}

@Composable
private fun ClaimChoiceToggle(choice: SharingClaimChoice, interaction: ClaimInteraction, status: String = choice.statusText()) {
    if (choice.forcedReason == null && !interaction.readOnly) Checkbox(choice.selected,
        enabled = interaction.enabled, onCheckedChange = { interaction.toggle(choice.selection) },
        modifier = Modifier.testTag(WalletUiTestTags.presentationDisclosureToggle(choice.selection.id)).semantics {
            contentDescription = choice.item.label
            stateDescription = status
        })
}

@Composable
private fun EffectiveClaimChildren(children: List<SharingClaimNode>, interaction: ClaimInteraction, technicalContext: Boolean = false) {
    val ordinary = if (technicalContext) children else children.filterNot { it.technical }
    val technical = if (technicalContext) emptyList() else children.filter { it.technical }
    var count by rememberSaveable(children.map { it.path.id }) { mutableStateOf(25) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ordinary.take(count).forEach { child -> key(child.path.id) { EffectiveClaim(child, interaction, technicalContext = technicalContext) } }
        if (ordinary.size > count) TextButton(onClick = { count += 25 }) { Text("Show more") }
        if (technical.isNotEmpty()) MetadataDisclosure("Technical details",
            initiallyExpanded = technical.any { it.initiallyExpanded || it.choice != null }) {
            technical.forEach { child -> key(child.path.id) { EffectiveClaim(child, interaction, technicalContext = true) } }
        }
    }
}

@Composable
private fun EffectiveClaim(node: SharingClaimNode, interaction: ClaimInteraction, showLabel: Boolean = true, technicalContext: Boolean = false) {
    val choice = node.choice
    val reason = choice?.statusText() ?: when {
        node.reason == "Included" -> "Shared"
        node.reason != null -> node.reason
        node.retention != null -> "Shared"
        else -> null
    }
    val suffix = node.retention?.takeIf { interaction.mixedRetention && reason != "Not shared" }?.suffix()
    val status = listOfNotNull(reason, suffix).joinToString(" · ").ifEmpty { null }
    Column(Modifier.testTag(WalletUiTestTags.claim(node.path.id)), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when (node.kind) {
            SharingClaimNode.Kind.Scalar -> {
                if (choice != null) ClaimChoice(choice, interaction, status = status ?: choice.statusText())
                else if (showLabel) Text(node.label, style = MaterialTheme.typography.titleSmall)
                node.value?.let { ClaimValue(it, node.path) }
                if (choice == null) status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            SharingClaimNode.Kind.Object -> {
                val body: @Composable () -> Unit = {
                    if (node.children.isEmpty() && !node.contextOnly) Text("No fields")
                    else EffectiveClaimChildren(node.children, interaction, technicalContext)
                }
                ClaimDetails(node, interaction, showLabel, status, body)
            }
            SharingClaimNode.Kind.Array -> {
                val body: @Composable () -> Unit = {
                    if (node.children.isEmpty() && !node.contextOnly) Text("No items")
                    val scalarOnly = !node.arrayUsesCards && node.children.all { it.kind == SharingClaimNode.Kind.Scalar }
                    var count by rememberSaveable(node.path.id) { mutableStateOf(25) }
                    node.children.take(count).forEach { child -> key(child.path.id) {
                        if (scalarOnly) EffectiveClaim(child, interaction,
                            showLabel = child.label.isNotBlank(), technicalContext = technicalContext)
                        else Column(Modifier.fillMaxWidth()
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp)).padding(12.dp)) {
                            EffectiveClaim(child, interaction, showLabel = child.label.isNotBlank(), technicalContext = technicalContext)
                        }
                    } }
                    if (node.children.size > count) TextButton(onClick = { count += 25 }) { Text("Show more") }
                }
                ClaimDetails(node, interaction, showLabel, status, body)
            }
        }
    }
}

@Composable
private fun ClaimDetails(
    node: SharingClaimNode,
    interaction: ClaimInteraction,
    showLabel: Boolean,
    status: String?,
    body: @Composable () -> Unit,
) {
    val choice = node.choice
    if (showLabel && node.label.isNotBlank()) {
        // Keep the retention statement visible and accessible even when the element is collapsed.
        MetadataDisclosure(node.label, initiallyExpanded = node.initiallyExpanded,
            supportingText = status,
            modifier = choice?.let { Modifier.testTag(WalletUiTestTags.presentationDisclosure(it.selection.id)) } ?: Modifier,
            leadingContent = choice?.let { { ClaimChoiceToggle(it, interaction, status ?: it.statusText()) } }, content = body)
    } else {
        choice?.let { ClaimChoice(it, interaction, status = status ?: it.statusText()) }
        if (choice == null) status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        body()
    }
}
