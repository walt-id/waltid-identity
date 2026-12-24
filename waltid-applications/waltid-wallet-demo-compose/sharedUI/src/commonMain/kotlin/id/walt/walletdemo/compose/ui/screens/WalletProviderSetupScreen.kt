package id.walt.walletdemo.compose.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import id.walt.walletdemo.compose.logic.WalletDemoProviderSetup
import id.walt.walletdemo.compose.logic.WalletDemoProviderChoice
import id.walt.walletdemo.compose.logic.WalletDemoProviderDescriptor
import id.walt.walletdemo.compose.logic.validWalletProviderSession
import id.walt.walletdemo.compose.logic.WalletDemoProviderDraft
import id.walt.walletdemo.compose.ui.components.SettingsChoiceRow
import id.walt.walletdemo.compose.ui.components.SettingsActionRow
import id.walt.walletdemo.compose.ui.components.SettingsNotice
import id.walt.walletdemo.compose.ui.components.WalletAccessScaffold
import id.walt.walletdemo.compose.ui.components.WalletAction
import id.walt.walletdemo.compose.ui.components.WalletActions
import id.walt.walletdemo.compose.ui.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun WalletProviderSetupScreen(
    setup: WalletDemoProviderSetup,
    initial: WalletDemoProviderDraft,
    onBack: () -> Unit,
    onConfirm: suspend (WalletDemoProviderDraft) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun confirm(draft: WalletDemoProviderDraft) {
        if (saving) return
        saving = true
        scope.launch {
            try { failed = !onConfirm(draft) } finally { saving = false }
        }
    }
    var choice by rememberSaveable(stateSaver = providerChoiceSaver) { mutableStateOf(initial.choice) }
    var addingProvider by rememberSaveable { mutableStateOf(false) }
    var token by remember { mutableStateOf(initial.bearerToken) }
    fun select(next: WalletDemoProviderChoice) {
        if (next != choice) token = ""
        choice = next
    }
    val preset = setup.preset
    fun back() {
        if (saving) return
        failed = false
        if (addingProvider) addingProvider = false else onBack()
    }
    val pages = if (addingProvider) listOf("picker", "custom") else listOf("picker")
    @Composable
    fun Picker(error: String?) {
        val editingCustom = choice is WalletDemoProviderChoice.Custom
        val available = (choice as? WalletDemoProviderChoice.Preset)?.let { it.id == preset?.id } ?: true
        WalletAccessScaffold(
            header = {
                Text(stringResource(Res.string.wallet_provider_setup_title), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium)
            },
            input = {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(stringResource(Res.string.wallet_provider_explanation))
                    if (setup.invalidPreset) SettingsNotice(stringResource(Res.string.wallet_provider_invalid_preset), error = true)
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SettingsChoiceRow(
                            title = stringResource(Res.string.wallet_provider_none),
                            detail = null,
                            selected = choice == WalletDemoProviderChoice.None,
                            onSelect = { select(WalletDemoProviderChoice.None) },
                            modifier = Modifier.testTag("wallet.provider.none"),
                        )
                        if (preset != null) {
                            SettingsChoiceRow(
                                title = preset.displayName,
                                detail = preset.destination,
                                selected = choice == WalletDemoProviderChoice.Preset(preset.id),
                                onSelect = { select(WalletDemoProviderChoice.Preset(preset.id)) },
                                modifier = Modifier.testTag("wallet.provider.configured"),
                            )
                        }
                        val custom = initial.choice as? WalletDemoProviderChoice.Custom
                        if (custom != null) SettingsChoiceRow(
                            title = custom.provider.displayName, detail = custom.provider.destination,
                            selected = choice == custom, onSelect = { select(custom) },
                        )
                    }
                    if (available && choice != WalletDemoProviderChoice.None) WalletProviderSessionField(token, { token = it }, enabled = true)
                    SettingsActionRow(
                        stringResource(if (editingCustom) Res.string.wallet_provider_edit else Res.string.wallet_provider_add),
                        { addingProvider = true },
                        Modifier.testTag(if (editingCustom) "wallet.provider.edit" else "wallet.provider.add"),
                    )
                }
            },
            feedback = { error?.let { SettingsNotice(it, error = true) } },
            actions = {
                WalletActions(
                    primary = WalletAction(stringResource(Res.string.issuance_done),
                        { confirm(WalletDemoProviderDraft(choice, token)) }, enabled = !saving && available && validWalletProviderSession(token), testTag = "wallet.provider.continue"),
                    secondary = WalletAction(stringResource(Res.string.settings_back), ::back, enabled = !saving, testTag = "wallet.provider.back"),
                )
            },
        )
    }
    NavDisplay(pages, onBack = ::back, entryDecorators = emptyList()) { page ->
        NavEntry(page) {
            val error = if (failed) stringResource(Res.string.wallet_provider_session_save_failed) else null
            if (page == "custom") CustomWalletProviderForm(WalletDemoProviderDraft(choice, token), error, saving, ::confirm, ::back)
            else Picker(error)
        }
    }
}

@Composable
private fun CustomWalletProviderForm(
    initial: WalletDemoProviderDraft,
    error: String?,
    saving: Boolean,
    onConfirm: (WalletDemoProviderDraft) -> Unit,
    onBack: () -> Unit,
) {
    val previous = (initial.choice as? WalletDemoProviderChoice.Custom)?.provider
    var name by remember { mutableStateOf(previous?.displayName.orEmpty()) }
    var origin by remember { mutableStateOf(previous?.baseUrl.orEmpty()) }
    var servicePath by remember { mutableStateOf(previous?.servicePath.orEmpty()) }
    var token by remember { mutableStateOf(if (previous == null) "" else initial.bearerToken) }
    var validationError by remember { mutableStateOf<String?>(null) }
    WalletAccessScaffold(
        header = {
            Text(stringResource(if (previous == null) Res.string.wallet_provider_add else Res.string.wallet_provider_edit), Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium)
        },
        input = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().testTag("wallet.provider.name"),
                    label = { Text(stringResource(Res.string.wallet_provider_name)) }, singleLine = true)
                OutlinedTextField(origin, { origin = it; token = "" }, Modifier.fillMaxWidth().testTag("wallet.provider.origin"),
                    label = { Text(stringResource(Res.string.wallet_provider_origin)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(servicePath, { servicePath = it; token = "" }, Modifier.fillMaxWidth().testTag("wallet.provider.service"),
                    label = { Text(stringResource(Res.string.wallet_provider_service)) },
                    placeholder = { Text("organization.tenant.service") }, singleLine = true)
                WalletProviderSessionField(token, { token = it }, enabled = true)
            }
        },
        feedback = {
            (validationError ?: error)?.let { SettingsNotice(it, error = true) }
        },
        actions = {
            WalletActions(
                primary = WalletAction(
                    stringResource(Res.string.issuance_done),
                    {
                        val provider = runCatching { WalletDemoProviderDescriptor(name.trim(), origin.trim(), servicePath.trim()) }
                        validationError = provider.exceptionOrNull()?.message
                        provider.getOrNull()?.let { onConfirm(WalletDemoProviderDraft(WalletDemoProviderChoice.Custom(it), token)) }
                    },
                    !saving && name.isNotBlank() && origin.isNotBlank() && servicePath.isNotBlank() && validWalletProviderSession(token),
                    "wallet.provider.saveCustom",
                ),
                secondary = WalletAction(stringResource(Res.string.pin_back), onBack, enabled = !saving, testTag = "wallet.provider.back"),
            )
        },
    )
}

@Composable
internal fun WalletProviderSessionSettings(provider: WalletDemoProviderDescriptor, onSave: suspend (String) -> Boolean) {
    val scope = rememberCoroutineScope()
    var token by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<Boolean?>(null) }
    Text(provider.displayName, style = MaterialTheme.typography.titleLarge)
    Text(provider.destination, style = MaterialTheme.typography.bodyMedium)
    fun save(value: String) {
        saving = true
        scope.launch {
            try {
                saved = onSave(value)
                if (saved == true) token = ""
            } finally {
                saving = false
            }
        }
    }
    WalletProviderSessionField(token, { token = it; saved = null }, enabled = !saving, saved = saved == true,
        help = stringResource(Res.string.wallet_provider_replace_help))
    WalletActions(
        primary = WalletAction(
            stringResource(Res.string.wallet_provider_save_session),
            { save(token) },
            enabled = !saving && token.isNotBlank() && validWalletProviderSession(token),
            testTag = "wallet.provider.saveSession",
        ),
        secondary = WalletAction(stringResource(Res.string.wallet_provider_remove_session), { save("") },
            enabled = !saving, testTag = "wallet.provider.removeSession"),
    )
    saved?.let { success ->
        SettingsNotice(stringResource(if (success) Res.string.wallet_provider_session_saved else Res.string.wallet_provider_session_save_failed),
            error = !success)
    }
}

@Composable
private fun WalletProviderSessionField(
    token: String,
    onChange: (String) -> Unit,
    enabled: Boolean,
    saved: Boolean = false,
    help: String = stringResource(Res.string.wallet_provider_session_help),
) {
    var hadInput by rememberSaveable { mutableStateOf(token.isNotEmpty()) }
    Text(help, style = MaterialTheme.typography.bodyMedium)
    if (!saved && hadInput && token.isEmpty()) Text(stringResource(Res.string.wallet_provider_lost_input))
    OutlinedTextField(
        token, { hadInput = it.isNotEmpty(); onChange(it) }, Modifier.fillMaxWidth().testTag("wallet.provider.session"),
        label = { Text(stringResource(Res.string.wallet_provider_session)) },
        singleLine = true,
        enabled = enabled,
        isError = !validWalletProviderSession(token),
        supportingText = if (validWalletProviderSession(token)) null else ({ Text(stringResource(Res.string.wallet_provider_invalid_session)) }),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
}

@Composable
internal fun WalletProviderRepair(setup: WalletDemoProviderSetup, onSave: suspend (WalletDemoProviderDraft) -> Boolean) {
    var editing by remember { mutableStateOf(false) }
    SettingsNotice(stringResource(Res.string.wallet_provider_unavailable), error = true)
    SettingsActionRow(stringResource(Res.string.wallet_provider_repair), { editing = true })
    if (editing) androidx.compose.ui.window.Dialog(
        onDismissRequest = { editing = false },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        WalletProviderSetupScreen(setup, WalletDemoProviderDraft(), { editing = false }, onSave)
    }
}
