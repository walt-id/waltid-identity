package id.walt.walletdemo.compose.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.migration.*
import id.walt.walletdemo.compose.ui.components.*
import id.walt.walletdemo.compose.ui.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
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
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current

    fun runAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = false
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    LaunchedEffect(restore) {
        if (restore != null) return@LaunchedEffect
        try {
            val current = wallet ?: openWallet().also { wallet = it }
            pending = current.pendingMigrationRestores()
        }
        catch (e: CancellationException) { throw e } catch (_: Exception) { error = true }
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
        passphrase = ""; confirmation = ""; offer = ""; selected = emptyList(); history = false; error = false; saved = false
    }
    val detail = export != null || file != null || review != null || restore != null || saved
    SystemBackHandler(enabled = detail || onboarding) { if (!busy) { if (detail && !onboarding) reset() else close() } }
    val picker = rememberMigrationPicker(draft, onPicked = { reset(); file = it }, onSaved = { reset(); saved = true },
        onError = { error = true }, onCancel = { passphrase = ""; confirmation = "" })
    val unavailable = stringResource(Res.string.migration_unavailable)
    val modifier = if (onboarding) Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp)
        else Modifier.fillMaxWidth().imePadding()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (onboarding) Text(stringResource(Res.string.migration_import), style = MaterialTheme.typography.headlineSmall)
        val dest = wallet
        val ex = export
        val imp = review
        val bytes = file
        val result = restore
        when {
            result != null -> {
                result.items.forEach {
                    val label = when (it.disposition) {
                        MigrationDisposition.Restored -> Res.string.migration_restored
                        MigrationDisposition.Skipped -> Res.string.migration_skipped
                        MigrationDisposition.Conflict -> Res.string.migration_conflict
                        MigrationDisposition.Pending -> Res.string.migration_request
                        MigrationDisposition.Reissued -> Res.string.migration_reissued
                    }
                    ListItem(headlineContent = { Text(it.item.credentialType) }, supportingContent = { Text(stringResource(label)) })
                }
                when (val next = step) {
                    is MigrationReissuanceStep.VisitIssuer -> if (onboarding) Text(stringResource(Res.string.migration_create_identity)) else {
                        Text(listOfNotNull(next.item.issuer, next.item.credentialType).joinToString(" · "), style = MaterialTheme.typography.titleSmall)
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
                    is MigrationReissuanceStep.Unavailable -> Text(unavailable)
                    MigrationReissuanceStep.Complete -> Text(stringResource(Res.string.migration_done))
                    null -> WalletActions(primary = WalletAction(stringResource(Res.string.migration_continue),
                        { runAction { step = result.nextReissuance() } }, !busy))
                }
            }
            ex != null || imp != null -> {
                val items = ex?.items ?: requireNotNull(imp).items
                val historyCount = ex?.historyCount ?: requireNotNull(imp).historyCount
                val hasCredentials = items.any { it.action != MigrationAction.Unavailable }
                val withHistory = historyCount > 0 && history
                if (ex != null && hasCredentials) Text(stringResource(Res.string.migration_include))
                for (item in items) {
                    val selectable = item.action != MigrationAction.Unavailable && (imp != null || item.action == MigrationAction.RestoreFromFile)
                    val action = when (item.action) {
                        MigrationAction.RestoreFromFile -> stringResource(if (ex != null) Res.string.migration_value else Res.string.migration_direct)
                        MigrationAction.RequestFromIssuer -> stringResource(if (ex != null) Res.string.migration_reference else Res.string.migration_request)
                        MigrationAction.Unavailable -> unavailable
                    }
                    MigrationToggle(item.credentialType, listOfNotNull(item.issuer, action).joinToString(" · "), item.id in selected,
                        !busy && selectable, "wallet.migrationItem." + item.credentialType) { checked -> selected = if (checked) selected + item.id else selected - item.id }
                }
                if (historyCount > 0) {
                    Text(stringResource(Res.string.migration_history_count, historyCount))
                    if (imp != null) {
                        MigrationToggle(stringResource(Res.string.migration_history), null, history, !busy, "wallet.migrationHistory") { history = it }
                    } else {
                        MigrationToggle(stringResource(Res.string.migration_include_history),
                            stringResource(Res.string.migration_history_limit), history, !busy,
                            "wallet.migrationIncludeHistory") { history = it }
                    }
                }
                if (!hasCredentials && historyCount == 0) {
                    Text(stringResource(if (imp != null) Res.string.migration_empty_import else Res.string.migration_empty_export))
                } else if (imp != null) {
                    WalletActions(primary = WalletAction(stringResource(Res.string.migration_apply), { runAction {
                        val receipt = imp.restore(selected.toSet(), withHistory)
                        restore = receipt
                        review = null
                        onRestored?.invoke(WalletImportSummary(
                            restored = receipt.items.count { it.disposition == MigrationDisposition.Restored },
                            pending = receipt.items.count { it.disposition == MigrationDisposition.Pending },
                            history = withHistory,
                        ))
                        onChanged()
                        step = receipt.nextReissuance()
                    } }, !busy && (selected.isNotEmpty() || withHistory), testTag = "wallet.migrationApply"))
                } else if (ex != null && (hasCredentials || withHistory)) {
                    MigrationPassword(passphrase, { passphrase = it }, stringResource(Res.string.migration_pass))
                    MigrationPassword(confirmation, { confirmation = it }, stringResource(Res.string.migration_confirm),
                        confirmation.isNotEmpty() && confirmation != passphrase, tag = "wallet.migrationConfirmation")
                    WalletActions(primary = WalletAction(stringResource(Res.string.migration_save), { runAction {
                        val buffer = Buffer()
                        val chars = passphrase.toCharArray()
                        passphrase = ""; confirmation = ""
                        try { ex.export(selected.toSet(), chars, buffer, includeHistory = withHistory) }
                        finally { chars.fill(0.toChar()) }
                        picker.save(buffer.readByteArray())
                    } }, !busy && passphrase.isNotEmpty() && passphrase == confirmation))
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
            else -> {
                if (saved) Text(stringResource(Res.string.migration_saved))
                WalletMigrationMenu(onboarding, !busy && dest != null, onExport = { runAction {
                    reset(); export = requireNotNull(dest).reviewMigrationExport(); history = true
                } }, onImport = { error = false; picker.open() })
                pending.forEach { receipt -> WalletNavigationRow(stringResource(Res.string.migration_resume), {
                    runAction { restore = receipt; step = receipt.nextReissuance() }
                }, enabled = !busy) }
            }
        }
        if (error) SettingsNotice(stringResource(if (step is MigrationReissuanceStep.VisitIssuer) Res.string.migration_issuer_failed else Res.string.migration_failed), error = true)
        if (detail || onboarding) TextButton(onClick = { if (onboarding) close() else reset() }, enabled = !busy) {
            Text(stringResource(Res.string.migration_back))
        }
    }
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
    mismatch: Boolean = false, tag: String = "wallet.migrationPassword",
) {
    OutlinedTextField(value, update, Modifier.testTag(tag).fillMaxWidth(), label = { Text(label) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), isError = mismatch,
        supportingText = if (mismatch) ({ Text(stringResource(Res.string.migration_mismatch)) }) else null,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
}

@Composable private fun MigrationToggle(title: String, summary: String?, checked: Boolean, enabled: Boolean, tag: String, change: (Boolean) -> Unit) {
    ListItem(headlineContent = { Text(title) }, supportingContent = summary?.let { { Text(it) } },
        trailingContent = { Checkbox(checked, null, enabled = enabled) },
        modifier = Modifier.testTag(tag).fillMaxWidth().heightIn(min = 56.dp).toggleable(checked, enabled, role = Role.Checkbox, onValueChange = change))
}
