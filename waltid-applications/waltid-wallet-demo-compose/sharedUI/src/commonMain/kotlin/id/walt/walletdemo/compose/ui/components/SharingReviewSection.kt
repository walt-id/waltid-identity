package id.walt.walletdemo.compose.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.WalletUiTestTags
import id.walt.walletdemo.compose.ui.resources.annex_required
import id.walt.walletdemo.compose.ui.resources.annex_optional
import id.walt.walletdemo.compose.ui.resources.Res
import org.jetbrains.compose.resources.stringResource

/** Rendering only; the host owns the review lifecycle and its single set of actions. */
@Composable
internal fun SharingReviewSection(
    review: WalletDemoSharingReview,
    information: List<SharingCredentialInformation>?,
    selectedCredentialOptions: Set<WalletDemoPresentationCredentialSelection>,
    selectedDisclosureOptions: Set<WalletDemoPresentationDisclosureSelection>,
    enabled: Boolean,
    onToggleCredential: (WalletDemoPresentationCredentialSelection) -> Unit,
    onToggleDisclosures: (Set<WalletDemoPresentationDisclosureSelection>) -> Unit,
    readOnly: Boolean = false,
    compact: Boolean = false,
    paymentReview: WalletDemoPaymentReview = WalletDemoPaymentReview.NotRequired,
    claimReview: WalletDemoClaimReview = WalletDemoClaimReview.Legacy,
    onRetryClaimReview: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val ready = claimReview as? WalletDemoClaimReview.Ready
    val hasAuthorizer = ready?.review?.transactions.orEmpty().any { it.authorizer != null }
    val options = remember(information, hasAuthorizer) {
        val cards = information.orEmpty()
        if (!hasAuthorizer) cards else {
            val ids = cards.groupBy({ it.summary.title }, { it.option.credentialId })
            cards.map { card ->
                val sameName = ids.getValue(card.summary.title).distinct()
                if (sameName.size < 2) return@map card
                val number = sameName.indexOf(card.option.credentialId) + 1
                card.copy(summary = card.summary.copy(title = "$number · ${card.summary.title}"))
            }
        }
    }
    val singleRequired = review.credentialOptions.singleOrNull()?.let { !review.allowsCredentialSelection(it) } == true
    val groups = remember(options, selectedCredentialOptions, selectedDisclosureOptions) {
        options.informationToShare(selectedCredentialOptions, selectedDisclosureOptions)
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag(WalletUiTestTags.PresentationReview),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SharingRequestSections(
            review.request, paymentReview = paymentReview,
            reviewed = ready,
            options = options,
        )
        ready?.review?.signInIdentity?.let { SignInIdentitySection(it) }

        if (information == null) Text("Loading credentials…", style = MaterialTheme.typography.bodyMedium)
        WalletSection(title = when {
            singleRequired -> null
            compact || review.credentialOptions.none(review::allowsCredentialSelection) -> "Requested credentials"
            else -> "Select credentials to share"
        }) {
            if (review.credentialOptions.isEmpty()) {
                Text("No credentials available", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
            }
            val annexC = review.request.readerTrust != null
            val showGroups = !annexC && review.credentialRequirements.any { !it.required || it.options.size > 1 }
            val labels = if (showGroups) review.credentialOptions.map { it.queryId }.distinct()
                .mapIndexed { index, id -> id to "Group ${index + 1}" }.toMap() else emptyMap()
            if (showGroups) review.credentialRequirements.forEach { requirement ->
                val choices = requirement.options.filter { labels.keys.containsAll(it) }
                    .joinToString(" or ") { it.joinToString(" and ", transform = labels::getValue) }
                if (choices.isNotEmpty()) {
                    val role = if (requirement.required) "Required" else "Optional"
                    Text("$role · $choices", modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
            }
            options.forEachIndexed { index, information ->
                if (index > 0) androidx.compose.material3.HorizontalDivider()
                val required = review.requiresQuery(information.option.queryId)
                labels[information.option.queryId]?.let {
                    Text(it, style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                }
                if (annexC) Text(
                    stringResource(if (required) Res.string.annex_required else Res.string.annex_optional),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                SharingCredentialRow(
                    information = information,
                    isHeading = singleRequired,
                    showAdditionalInformationHint = claimReview is WalletDemoClaimReview.Legacy,
                    selectedCredentialOptions = selectedCredentialOptions,
                    enabled = enabled,
                    readOnly = readOnly || !review.allowsCredentialSelection(information.option),
                    onToggleCredential = onToggleCredential,
                    hasAlternatives = required &&
                        review.credentialOptions.count { it.queryId == information.option.queryId } > 1,
                )
                val option = information.option
                if (option.groupedChoices && option.disclosureChoices.size > 1 && option.selection in selectedCredentialOptions) {
                    val current = selectedDisclosureOptions.forSelectedCredentials(setOf(option.selection))
                    option.disclosureChoices.forEachIndexed { choiceIndex, paths ->
                        val choice = option.disclosuresFor(paths)
                        if (!readOnly || choice == current) {
                            ReviewCredentialChoice(
                                selected = choice == current, multiple = false, enabled = enabled,
                                readOnly = readOnly,
                                onSelect = { if (choice != current) onToggleDisclosures((choice - current) + (current - choice)) },
                            ) {
                                val names = paths.joinToString(", ") { path -> option.disclosures.first { it.path == path }.label }
                                Text("Option ${choiceIndex + 1} · ${names.ifEmpty { "Required information only" }}")
                            }
                        }
                    }
                }
            }
        }
        if (claimReview is WalletDemoClaimReview.Loading && !review.hasCompleteCredentialSelection(selectedCredentialOptions)) {
            Text("Select the required credentials to review what you will share.")
        } else if (claimReview !is WalletDemoClaimReview.Legacy) EffectiveSharingInformationSection(
            claimReview, enabled, readOnly, { onToggleDisclosures(setOf(it)) }, onRetryClaimReview, showCredentialTitle = !singleRequired)
        else if (information != null) SharingInformationSection(groups, selectedDisclosureOptions,
            enabled, readOnly, showCredentialTitle = !singleRequired) { onToggleDisclosures(setOf(it)) }

    }
}

/** The host uses this same snapshot to gate confirmation until the reviewed values are rendered. */
@Composable
internal fun rememberSharingInformation(
    options: List<WalletDemoPresentationCredentialOption>,
    includeDisclosures: Boolean,
): State<List<SharingCredentialInformation>?> =
    key(options, includeDisclosures) {
        produceState<List<SharingCredentialInformation>?>(null) {
            value = withContext(Dispatchers.Default) { options.map { it.toSharingInformation(includeDisclosures = includeDisclosures) } }
        }
    }
