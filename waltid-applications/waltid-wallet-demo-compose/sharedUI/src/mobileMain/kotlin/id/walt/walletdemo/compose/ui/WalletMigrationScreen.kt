package id.walt.walletdemo.compose.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import id.walt.walletdemo.compose.ui.screens.historyResultLabel
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletFailure
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.migration.*
import id.walt.walletdemo.compose.ui.components.*
import id.walt.walletdemo.compose.ui.resources.*
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun WalletMigrationScreen(openWallet: suspend () -> Wallet, onRestored: ((WalletImportSummary) -> Unit)?, close: () -> Unit,
    onChanged: () -> Unit, onIssuance: (IssuanceSession) -> Unit, onDeferred: (String) -> Unit) {
    val onboarding = onRestored != null
    val draft = rememberMigrationDraft()
    val rotating = migrationRecreatingHost()
    var wallet by remember { mutableStateOf<Wallet?>(null) }
    var export by draft.export
    var review by draft.review
    var file by draft.file
    var restore by draft.restore
    var pending by remember { mutableStateOf(emptyList<MigrationRestore>()) }
    var step by draft.step
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    var history by rememberSaveable { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var offer by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<StringResource?>(null) }
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current

    fun runAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = when {
                    WalletFailure.classify(e) == WalletFailure.historyTooLarge -> Res.string.migration_history_limit
                    step is MigrationReissuanceStep.VisitIssuer -> Res.string.migration_issuer_failed
                    else -> Res.string.migration_failed
                }
            }
            finally { busy = false }
        }
    }
    LaunchedEffect(restore) {
        if (restore != null) return@LaunchedEffect
        try {
            val current = wallet ?: openWallet().also { wallet = it }
            pending = current.pendingMigrationRestores()
        }
        catch (e: CancellationException) { throw e } catch (_: Exception) { error = Res.string.migration_failed }
    }
    val currentReview by rememberUpdatedState(review)
    LaunchedEffect(Unit) {
        try { kotlinx.coroutines.awaitCancellation() } finally {
            if (!rotating()) withContext(NonCancellable) { currentReview?.discard(); draft.clear() }
        }
    }
    fun reset() {
        val previous = review
        if (previous != null) scope.launch { previous.discard() }
        file = null; review = null; export = null; step = null; restore = null
        passphrase = ""; confirmation = ""; offer = ""; selected = emptyList(); history = false; error = null; saved = false
    }
    val detail = export != null || file != null || review != null || restore != null
    val back = { if (!busy) { if (detail && !onboarding) reset() else close() } }
    SystemBackHandler(enabled = detail || onboarding, onBack = back)
    val picker = rememberMigrationPicker(draft, onPicked = { reset(); file = it }, onSaved = { reset(); saved = true },
        onError = { error = Res.string.migration_failed }, onCancel = { passphrase = ""; confirmation = "" })
    val unavailable = stringResource(Res.string.migration_unavailable)
    val dest = wallet
    val ex = export
    val imp = review
    val bytes = file
    val result = restore
    val items = ex?.items ?: imp?.items.orEmpty()
    val eligible = items.count { it.action != MigrationAction.Unavailable }
    val count = ex?.historyCount ?: imp?.historyCount ?: 0
    val withHistory = count > 0 && history
    val validPassword = ex != null && validExportPassphrase(passphrase)
    val hasContent = withHistory || (if (ex != null) eligible > 0 else selected.isNotEmpty())
    val reviewing = ex != null || imp != null
    val included = if (withHistory) count else 0
    if (!detail) {
        MigrationMenuLayout(onboarding, back, busy) {
            if (saved) Text(stringResource(Res.string.migration_saved))
            WalletMigrationMenu(onboarding, !busy && dest != null, onExport = { runAction {
                reset(); export = requireNotNull(dest).reviewMigrationExport(); history = true
            } }, onImport = { error = null; picker.open() })
            pending.forEach { receipt -> WalletNavigationRow(stringResource(Res.string.migration_resume), {
                runAction { restore = receipt; step = receipt.nextReissuance() }
            }, enabled = !busy) }
            error?.let { SettingsNotice(stringResource(it), error = true) }
        }
        return
    }
    ReviewScaffold(
        modifier = if (onboarding) Modifier.safeDrawingPadding() else Modifier,
        header = { MigrationHeader(onboarding, back, busy) },
        feedback = if (!reviewing || (eligible == 0 && count == 0)) null else ({
            if (withHistory && error == Res.string.migration_history_limit) {
                Text(stringResource(Res.string.migration_history_limit), color = MaterialTheme.colorScheme.error)
            } else Text(when {
                !hasContent -> stringResource(Res.string.migration_none)
                ex != null -> stringResource(Res.string.migration_export_summary, selected.size, eligible - selected.size, included)
                else -> stringResource(Res.string.migration_selection_summary, selected.size, included)
            }, style = MaterialTheme.typography.bodyMedium)
        }),
        actions = if (!reviewing || (eligible == 0 && count == 0)) null else ({
            if (imp != null) {
                WalletActions(primary = WalletAction(stringResource(Res.string.migration_apply), { runAction {
                    val receipt = imp.restore(selected.toSet(), withHistory)
                    restore = receipt
                    review = null
                    onRestored?.invoke(WalletImportSummary(
                        restored = receipt.items.count { it.disposition == MigrationDisposition.Restored },
                        pending = receipt.items.count { it.disposition == MigrationDisposition.Pending },
                        history = receipt.history?.added,
                    ))
                    onChanged()
                    step = receipt.nextReissuance()
                } }, !busy && (selected.isNotEmpty() || withHistory), testTag = "wallet.migrationApply"))
            } else if (ex != null) {
                WalletActions(primary = WalletAction(stringResource(Res.string.migration_save), { runAction {
                    val buffer = Buffer()
                    val chars = passphrase.toCharArray()
                    passphrase = ""; confirmation = ""
                    try { ex.export(selected.toSet(), chars, buffer, includeHistory = withHistory) }
                    finally { chars.fill(0.toChar()) }
                    picker.save(buffer.readByteArray())
                } }, !busy && hasContent && validPassword && passphrase == confirmation))
            }
        }),
    ) {
        when {
            result != null -> {
                result.history?.let {
                    Text(historyResultLabel(it.added))
                    if (it.suppressed > 0) Text(stringResource(Res.string.migration_suppressed, it.suppressed))
                }
                result.items.forEach {
                    val label = when (it.disposition) {
                        MigrationDisposition.Restored -> Res.string.migration_restored
                        MigrationDisposition.Skipped -> Res.string.migration_skipped
                        MigrationDisposition.Conflict -> Res.string.migration_conflict
                        MigrationDisposition.Pending -> Res.string.migration_request
                        MigrationDisposition.Reissued -> Res.string.migration_reissued
                    }
                    ListItem(headlineContent = { Text(it.item.reviewTitle()) }, supportingContent = { Text(stringResource(label)) })
                }
                if (result.items.any { it.disposition == MigrationDisposition.Reissued }) {
                    Text(stringResource(Res.string.migration_reissued_note), style = MaterialTheme.typography.bodySmall)
                }
                when (val next = step) {
                    is MigrationReissuanceStep.VisitIssuer -> if (onboarding) Text(stringResource(Res.string.migration_create_identity)) else {
                        Text(listOfNotNull(next.item.issuer, next.item.reviewTitle()).joinToString(" · "), style = MaterialTheme.typography.titleSmall)
                        TextButton(onClick = { runAction { uriHandler.openUri(next.begin()) } }) { Text(stringResource(Res.string.migration_visit)) }
                        OutlinedTextField(offer, { offer = it }, label = { Text(stringResource(Res.string.migration_offer)) }, singleLine = true)
                        WalletActions(primary = WalletAction(stringResource(Res.string.migration_review), {
                            runAction { onIssuance(next.reviewOffer(IssuanceRequest(CredentialOfferInput.Uri(offer)))) }
                        }, !busy && offer.isNotBlank()))
                    }
                    is MigrationReissuanceStep.ReviewOffer -> WalletActions(primary = WalletAction(stringResource(Res.string.migration_review),
                        { onIssuance(next.session) }, !onboarding && !busy))
                    is MigrationReissuanceStep.ResumeDeferred -> WalletActions(primary = WalletAction(stringResource(Res.string.migration_resume_deferred),
                        { onDeferred(next.continuationId.value) }, !onboarding && !busy))
                    is MigrationReissuanceStep.AwaitingIssuance -> Text(stringResource(Res.string.migration_pending))
                    is MigrationReissuanceStep.Unavailable -> {
                        Text(stringResource(Res.string.migration_waiting, next.item.reviewTitle()))
                        if (next.canPostpone) TextButton(onClick = { runAction {
                            offer = ""
                            step = result.postponeUnavailable(next.item.id)
                        } }) { Text(stringResource(Res.string.migration_postpone)) }
                    }
                    MigrationReissuanceStep.Complete -> Text(stringResource(Res.string.migration_done))
                    null -> WalletActions(primary = WalletAction(stringResource(Res.string.migration_continue),
                        { runAction { step = result.nextReissuance() } }, !busy))
                }
            }
            reviewing -> {
                if (ex != null && eligible > 0) Text(stringResource(Res.string.migration_include))
                if (imp != null && (items.any { it.action == MigrationAction.RestoreFromFile } || count > 0)) {
                    Text(stringResource(Res.string.migration_duplicates), style = MaterialTheme.typography.bodySmall)
                }
                if (items.isNotEmpty()) WalletSection {
                    items.forEachIndexed { index, item ->
                        if (index > 0) SettingsDivider()
                        val checked = item.id in selected
                        val selectable = item.action != MigrationAction.Unavailable && (imp != null || item.action == MigrationAction.RestoreFromFile)
                        val action = when {
                            item.action == MigrationAction.Unavailable -> unavailable
                            ex != null -> stringResource(if (checked) Res.string.migration_value else Res.string.migration_reference)
                            item.action == MigrationAction.RestoreFromFile -> stringResource(Res.string.migration_direct)
                            else -> stringResource(Res.string.migration_request)
                        }
                        val detail = listOfNotNull(item.issuer, action).joinToString(" · ")
                        val tag = Modifier.testTag("wallet.migrationItem." + item.credentialType + (item.reviewNumber?.let { ".$it" } ?: ""))
                        if (selectable) SettingsToggleRow(item.reviewTitle(), checked, {
                            selected = if (it) selected + item.id else selected - item.id
                        }, tag, detail = detail, enabled = !busy)
                        else ListItem({ Text(item.reviewTitle()) }, tag, supportingContent = { Text(detail) },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow))
                    }
                }
                if (count > 0) WalletSection {
                    SettingsToggleRow(stringResource(if (ex != null) Res.string.migration_include_history else Res.string.migration_history),
                        history, { history = it }, Modifier.testTag(if (ex != null) "wallet.migrationIncludeHistory" else "wallet.migrationHistory"),
                        detail = stringResource(Res.string.migration_history_count, count), enabled = !busy)
                }
                if (eligible == 0 && count == 0) {
                    Text(stringResource(if (imp != null) Res.string.migration_empty_import else Res.string.migration_empty_export))
                } else if (ex != null) {
                    Text(stringResource(Res.string.migration_password_rules), style = MaterialTheme.typography.bodySmall)
                    MigrationPassword(passphrase, { passphrase = it }, stringResource(Res.string.migration_pass),
                        error = if (passphrase.isNotEmpty() && !validPassword)
                            stringResource(Res.string.migration_password_length, passphrase.encodeToByteArray().size) else null,
                        imeAction = ImeAction.Next, enabled = hasContent)
                    MigrationPassword(confirmation, { confirmation = it }, stringResource(Res.string.migration_confirm),
                        error = if (confirmation.isNotEmpty() && confirmation != passphrase)
                            stringResource(Res.string.migration_mismatch) else null,
                        tag = "wallet.migrationConfirmation", enabled = hasContent)
                }
            }
            bytes != null -> {
                MigrationPassword(passphrase, { passphrase = it }, stringResource(Res.string.migration_pass))
                WalletActions(primary = WalletAction(stringResource(Res.string.migration_unlock), { runAction {
                    val chars = passphrase.toCharArray()
                    passphrase = ""
                    try { review = requireNotNull(dest).previewMigrationImport(Buffer().apply { write(bytes) }, chars) }
                    finally { chars.fill(0.toChar()) }
                    file = null; selected = emptyList(); history = false
                } }, !busy && passphrase.isNotEmpty(), testTag = "wallet.migrationUnlock"))
            }
        }
        error?.takeUnless { it == Res.string.migration_history_limit }?.let { SettingsNotice(stringResource(it), error = true) }
    }
}

@Composable
private fun MigrationItem.reviewTitle(): String {
    val title = credentialName ?: credentialType
    val number = reviewNumber ?: return title
    val format = LocalWalletTimeFormatter.current
    return listOfNotNull("$title · #$number",
        validFrom?.let { stringResource(Res.string.migration_from, format(Instant.fromEpochSeconds(it)).fullText) },
        validUntil?.let { stringResource(Res.string.migration_until, format(Instant.fromEpochSeconds(it)).fullText) },
    ).joinToString("\n")
}

@Composable
internal fun WalletMigrationMenu(onboarding: Boolean, enabled: Boolean, onExport: () -> Unit, onImport: () -> Unit) {
    if (!onboarding) WalletNavigationRow(stringResource(Res.string.migration_export), onExport,
        Modifier.testTag("wallet.migrationExport"), enabled = enabled)
    WalletNavigationRow(stringResource(if (onboarding) Res.string.migration_open else Res.string.migration_import), onImport,
        Modifier.testTag("wallet.migrationImport"), enabled = enabled)
}

@Composable private fun MigrationPassword(
    value: String, update: (String) -> Unit, label: String,
    error: String? = null, imeAction: ImeAction = ImeAction.Done, tag: String = "wallet.migrationPassword", enabled: Boolean = true,
) {
    OutlinedTextField(value, update, Modifier.testTag(tag).fillMaxWidth(), label = { Text(label) }, singleLine = true,
        enabled = enabled, visualTransformation = PasswordVisualTransformation(), isError = error != null,
        supportingText = if (error != null) ({ Text(error) }) else null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = imeAction))
}

@Composable
private fun MigrationHeader(onboarding: Boolean, back: () -> Unit, busy: Boolean) {
    WalletScreenHeader(stringResource(if (onboarding) Res.string.migration_import else Res.string.migration_title), leading = {
        WalletHeaderButton(back, Modifier.testTag(WalletUiTestTags.SettingsBack), enabled = !busy) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.migration_back))
        }
    })
}

@Composable
internal fun MigrationMenuLayout(onboarding: Boolean, back: () -> Unit, busy: Boolean, body: @Composable ColumnScope.() -> Unit) {
    Column(if (onboarding) Modifier.fillMaxSize().safeDrawingPadding() else Modifier.fillMaxWidth()) {
        MigrationHeader(onboarding, back, busy)
        Column(Modifier.verticalScroll(rememberScrollState()).fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp), content = body)
    }
}
