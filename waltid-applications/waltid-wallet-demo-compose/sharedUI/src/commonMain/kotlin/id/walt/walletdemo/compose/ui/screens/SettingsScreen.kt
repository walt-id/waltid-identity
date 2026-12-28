package id.walt.walletdemo.compose.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import androidx.navigation3.ui.defaultPredictivePopTransitionSpec
import id.walt.walletdemo.compose.ui.LocalWalletSheet
import id.walt.walletdemo.compose.ui.LocalWalletVisualPreferences
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.supportsPickerReviewOverride
import id.walt.walletdemo.compose.ui.SystemBackHandler
import id.walt.walletdemo.compose.ui.WalletUiTestTags
import id.walt.walletdemo.compose.ui.components.*
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal enum class SettingsDestination(val title: StringResource) {
    Main(Res.string.settings_title),
    CredentialStatus(Res.string.credential_status_title),
    WalletAccess(Res.string.settings_wallet_access),
    WalletProvider(Res.string.wallet_provider_settings),
    SigningKey(Res.string.settings_signing_key),
    ImportExport(Res.string.migration_title),
    Technical(Res.string.settings_technical),
    Nearby(Res.string.settings_nearby),
    Connection(Res.string.settings_connection),
    Server(Res.string.settings_server),
    ReaderAuthentication(Res.string.settings_reader_authentication),
    DigitalCredentialsApi(Res.string.settings_dc_api),
}

@Composable
internal fun SettingsScreen(
    state: WalletDemoUiState,
    onShowDcApiPresentationPreviewChange: (Boolean) -> Unit,
    onProximityTransportProfileChange: ((WalletDemoProximityTransportProfile) -> Unit)?,
    onBack: () -> Unit,
    onIdentityAction: (String) -> Unit,
    onRefreshIdentityDetails: () -> Unit,
    onLock: () -> Unit,
    onResetWallet: () -> Unit,
    onRequestSigningProtectionChange: (WalletDemoSigningProtection) -> Unit,
    onConfirmSigningProtectionChange: () -> Unit,
    onCancelSigningProtectionChange: () -> Unit,
    onSignOut: (() -> Unit)? = null,
    readerTrustSettingsContent: (@Composable () -> Unit)? = null,
    readerTrustPolicySummary: String? = null,
    onProximityApprovalModeChange: ((WalletDemoProximityApprovalMode) -> Unit)? = null,
    resetWalletDescription: String? = null,
    allowWalletReset: Boolean = true,
    serverSettingsContent: (@Composable () -> Unit)? = null,
    initialDestination: SettingsDestination = SettingsDestination.Main,
    walletAccessContent: (@Composable () -> Unit)? = null,
    onCancelPinChange: () -> Unit = {},
    onClose: (() -> Unit)? = null,
    closeEnabled: Boolean = true,
    showHeader: Boolean = true,
    onDismissStatusMessage: ((String) -> Unit)? = null,
    onUpdateProviderSession: suspend (String) -> Boolean = { false },
    onRepairProvider: suspend (WalletDemoProviderDraft) -> Boolean = { false },
) {
    val migration = id.walt.walletdemo.compose.ui.LocalWalletMigration.current
    val currentState by rememberUpdatedState(state)
    val currentReaderPolicy by rememberUpdatedState(readerTrustPolicySummary)
    val currentClose by rememberUpdatedState(onClose)
    val currentCloseEnabled by rememberUpdatedState(closeEnabled)
    var deleteRecovery by remember { mutableStateOf<String?>(null) }
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var path by rememberSaveable(initialDestination, stateSaver = listSaver(
        save = { entries: List<SettingsDestination> -> entries.map { it.name } },
        restore = { entries -> entries.map(SettingsDestination::valueOf).filter { supportsPickerReviewOverride || it != SettingsDestination.DigitalCredentialsApi }.takeIf { it.firstOrNull() == initialDestination } ?: listOf(initialDestination) },
    )) { mutableStateOf(listOf(initialDestination)) }
    val back = {
        if (currentState.access.pinChange != null) onCancelPinChange()
        else if (path.size > 1) path = path.dropLast(1) else onBack()
    }
    fun open(destination: SettingsDestination) { path = path + destination }
    SystemBackHandler(enabled = path.size == 1, onBack = back)
    val reduceMotion = LocalWalletVisualPreferences.current.reduceMotion
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val predictivePop = defaultPredictivePopTransitionSpec<SettingsDestination>()
    val sheetMotion = rememberWalletSheetNavigationMotion()

    val fillViewport = !LocalWalletSheet.current
    val pageSize = if (fillViewport) Modifier.fillMaxSize() else Modifier.fillMaxWidth()
    val header: @Composable (SettingsDestination) -> Unit = { destination ->
        if (showHeader && destination != SettingsDestination.ImportExport && (destination != SettingsDestination.WalletAccess || currentState.access.pinChange == null))
            WalletScreenHeader(stringResource(destination.title), leading = {
                WalletHeaderButton(back, Modifier.testTag(WalletUiTestTags.SettingsBack)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.settings_back))
                }
            }) {
                currentClose?.let { close ->
                    WalletHeaderButton(close, enabled = currentCloseEnabled, modifier = Modifier.testTag("wallet.sheet.close")) {
                        WalletIcon(WalletSymbol.Decline, "Close request")
                    }
                }
            }
    }
    Surface(pageSize.testTag(WalletUiTestTags.SettingsScreen), color = MaterialTheme.colorScheme.background) {
        Column(pageSize.then(if (fillViewport) Modifier else Modifier.safeDrawingPadding())) {
            if (!fillViewport) header(path.last())
            NavDisplay(backStack = path, modifier = Modifier.weight(1f, fill = fillViewport), onBack = back,
                sizeTransform = walletNavigationSizeTransform(reduceMotion || !fillViewport),
                transitionSpec = { if (fillViewport) walletNavigationMotion(true, reduceMotion, rtl) else sheetMotion(true) },
                popTransitionSpec = { if (fillViewport) walletNavigationMotion(false, reduceMotion, rtl) else sheetMotion(false) },
                predictivePopTransitionSpec = if (!fillViewport) ({ _ -> sheetMotion(false) })
                    else if (reduceMotion) ({ _ -> walletNavigationMotion(false, true, rtl) }) else predictivePop,
            ) { destination ->
                NavEntry(destination) {
                    Column(pageSize.walletNavigationBackground().then(if (fillViewport) Modifier.safeDrawingPadding() else Modifier)) {
                        if (fillViewport) header(destination)
                        if (destination == SettingsDestination.ImportExport) {
                            migration?.invoke(null, back)
                            return@NavEntry
                        }
                        if (destination == SettingsDestination.WalletAccess) {
                            walletAccessContent?.invoke()
                            return@NavEntry
                        }
                        Column(
                            Modifier.weight(1f, fill = fillViewport).verticalScroll(rememberScrollState()).fillMaxWidth()
                                .wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = WalletContentMaxWidth)
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            currentState.sharingSettingsError?.let { SettingsNotice(it, error = true) }
                            when (destination) {
                                SettingsDestination.Main -> {
                                    serverSettingsContent?.let {
                                        WalletSection {
                                            WalletNavigationRow(
                                                stringResource(Res.string.settings_server),
                                                { open(SettingsDestination.Server) },
                                                Modifier.testTag(WalletUiTestTags.SettingsServer),
                                                summary = stringResource(Res.string.settings_server_subtitle),
                                                icon = { SettingsSymbol(Res.drawable.settings_connection) },
                                            )
                                        }
                                    }
                                    WalletSection(stringResource(Res.string.settings_wallet)) {
                                        if (currentState.pinLockEnabled) {
                                            if (walletAccessContent != null) {
                                                WalletNavigationRow(stringResource(Res.string.settings_wallet_access),
                                                    { open(SettingsDestination.WalletAccess) }, Modifier.testTag(WalletUiTestTags.SettingsWalletAccess),
                                                    summary = stringResource(Res.string.settings_wallet_access_summary), icon = { Icon(Icons.Default.Lock, null) })
                                                SettingsDivider()
                                            }
                                            WalletNavigationRow(stringResource(Res.string.settings_signing_key),
                                                { open(SettingsDestination.SigningKey) }, Modifier.testTag(WalletUiTestTags.SettingsSigningKey), summary = stringResource(Res.string.settings_key_subtitle),
                                                icon = { SettingsSymbol(Res.drawable.settings_key) })
                                            SettingsDivider()
                                        }
                                        if (currentState.walletProvider != null || currentState.walletProviderSetup != null) {
                                            WalletNavigationRow(stringResource(Res.string.wallet_provider_settings),
                                                { open(SettingsDestination.WalletProvider) }, Modifier.testTag("wallet.settings.provider"),
                                                summary = currentState.walletProvider?.displayName ?: stringResource(Res.string.wallet_provider_repair),
                                                icon = { SettingsSymbol(Res.drawable.settings_connection) })
                                            SettingsDivider()
                                        }
                                        if (migration != null) {
                                            WalletNavigationRow(stringResource(Res.string.migration_title), { open(SettingsDestination.ImportExport) },
                                                Modifier.testTag("wallet.settingsMigration"), summary = stringResource(Res.string.migration_summary),
                                                icon = { SettingsSymbol(Res.drawable.settings_transfer) })
                                            SettingsDivider()
                                        }
                                        WalletNavigationRow(stringResource(Res.string.credential_status_title),
                                            { open(SettingsDestination.CredentialStatus) }, Modifier.testTag("settings-credential-status"),
                                            summary = stringResource(Res.string.credential_status_settings_summary),
                                            icon = { WalletIcon(WalletSymbol.StatusClear, null) })
                                        SettingsDivider()
                                        WalletNavigationRow(stringResource(Res.string.settings_technical),
                                            { open(SettingsDestination.Technical) }, Modifier.testTag(WalletUiTestTags.SettingsTechnicalDetails), summary = stringResource(Res.string.settings_technical_subtitle),
                                            icon = { SettingsSymbol(Res.drawable.settings_code) })
                                    }
                                    if (currentState.pinLockEnabled && onProximityTransportProfileChange != null) {
                                        WalletSection(stringResource(Res.string.settings_sharing),
                                            modifier = Modifier.testTag(WalletUiTestTags.SettingsCredentialSharing)) {
                                            WalletNavigationRow(stringResource(Res.string.settings_nearby),
                                                { open(SettingsDestination.Nearby) },
                                                Modifier.testTag(WalletUiTestTags.SettingsProximityPresentation),
                                                summary = stringResource(currentState.proximityTransportProfile.titleResource),
                                                icon = { SettingsSymbol(Res.drawable.settings_nearby) })
                                        }
                                    }
                                    if (currentState.pinLockEnabled && supportsPickerReviewOverride) {
                                        WalletSection {
                                            WalletNavigationRow(stringResource(Res.string.settings_dc_api),
                                                { open(SettingsDestination.DigitalCredentialsApi) },
                                                Modifier.testTag(WalletUiTestTags.SettingsDigitalCredentialsApi),
                                                icon = { SettingsSymbol(Res.drawable.settings_code) })
                                        }
                                    }
                                    WalletSection {
                                        if (currentState.pinLockEnabled) {
                                            SettingsActionRow(stringResource(Res.string.settings_lock), onLock,
                                                Modifier.testTag(WalletUiTestTags.SettingsLock), icon = { Icon(Icons.Default.Lock, null) })
                                            SettingsDivider()
                                        }
                                        onSignOut?.let { signOut ->
                                            SettingsActionRow(stringResource(Res.string.settings_sign_out), signOut,
                                                Modifier.testTag(WalletUiTestTags.SettingsSignOut),
                                                icon = { Icon(Icons.AutoMirrored.Filled.ExitToApp, null) })
                                            if (allowWalletReset) SettingsDivider()
                                        }
                                        if (allowWalletReset) {
                                            SettingsActionRow(stringResource(Res.string.settings_reset), { confirmReset = true },
                                                Modifier.testTag(WalletUiTestTags.SettingsReset), destructive = true,
                                                icon = { Icon(Icons.Default.Refresh, null) })
                                        }
                                    }
                                }
                                SettingsDestination.WalletAccess -> walletAccessContent?.invoke()
                                SettingsDestination.WalletProvider -> {
                                    currentState.walletProvider?.let { WalletProviderSessionSettings(it, onUpdateProviderSession) }
                                    currentState.walletProviderSetup?.let { setup ->
                                        WalletProviderRepair(setup) { draft ->
                                            onRepairProvider(draft).also { saved -> if (saved) back() }
                                        }
                                    }
                                }
                                SettingsDestination.ImportExport -> Unit
                                SettingsDestination.SigningKey -> {
                                    when (val details = currentState.identityDetails) {
                                        WalletDemoIdentityDetailsState.Loading -> CircularProgressIndicator()
                                        WalletDemoIdentityDetailsState.Unsupported -> SigningProtectionSettings(currentState, currentState.session as? WalletSessionState.Ready, onRequestSigningProtectionChange)
                                        is WalletDemoIdentityDetailsState.Failed -> WalletSection {
                                            SettingsNotice(details.message, error = true)
                                            SettingsActionRow(stringResource(Res.string.settings_try_again), onRefreshIdentityDetails)
                                        }
                                        is WalletDemoIdentityDetailsState.Available -> {
                                            val identity = details.details
                                            WalletSection(stringResource(Res.string.setup_summary),
                                                footer = stringResource(Res.string.settings_change_key_notice)) {
                                                SigningKeySummary(identity.recovery, identity.storage, identity.authorization)
                                                if (identity.recoveryProviderId != null || identity.earlierRecovery.isNotEmpty()) {
                                                    MetadataDisclosure(stringResource(Res.string.settings_backup_details), initiallyExpanded = false,
                                                        modifier = Modifier.padding(horizontal = 16.dp)) {
                                                        identity.recoveryProviderId?.let { SettingsDetailRow(stringResource(Res.string.settings_backup_provider_id), it) }
                                                        if (identity.earlierRecovery.isNotEmpty()) Text(stringResource(Res.string.settings_earlier_recovery), Modifier.padding(horizontal = 16.dp))
                                                        identity.earlierRecovery.forEach { Text(it, Modifier.padding(horizontal = 16.dp)) }
                                                    }
                                                }
                                                SettingsDivider()
                                                SettingsDetailRow(stringResource(Res.string.settings_key_protection), identity.protection)
                                                SettingsDivider()
                                                SettingsDetailRow(stringResource(Res.string.settings_key_origin), identity.origin)
                                            }
                                            if (identity.choices.isNotEmpty() || currentState.identityProgress != null || currentState.identityError != null)
                                                WalletSection(stringResource(Res.string.settings_key_backup)) {
                                                identity.choices.forEachIndexed { index, choice ->
                                                    if (index > 0) SettingsDivider()
                                                    SettingsActionRow(choice.title, {
                                                        if (choice.destructive) deleteRecovery = choice.id else onIdentityAction(choice.id)
                                                    }, detail = choice.detail, enabled = !currentState.identityBusy,
                                                        destructive = choice.destructive,
                                                        icon = { if (choice.destructive) Icon(Icons.Default.Delete, null) else SettingsSymbol(Res.drawable.settings_backup) })
                                                }
                                                currentState.identityProgress?.let { SettingsNotice(it); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                                                currentState.identityError?.let { SettingsNotice(it, error = true) }
                                            }
                                            if (identity.providerFailures.isNotEmpty()) ProviderAvailability(identity.providerFailures, !currentState.identityBusy, onRefreshIdentityDetails)
                                        }
                                    }
                                }
                                SettingsDestination.Technical -> {
                                    (currentState.session as? WalletSessionState.Ready)?.did?.let { did ->
                                        SettingsCopyRow(stringResource(Res.string.settings_did), did,
                                            WalletUiTestTags.SettingsDid, WalletUiTestTags.SettingsDidCopy, stringResource(Res.string.settings_copy_did), stringResource(Res.string.settings_did_copied))
                                    }
                                    SettingsCopyRow(stringResource(Res.string.settings_key_id), (currentState.session as? WalletSessionState.Ready)?.keyId,
                                        WalletUiTestTags.SettingsKeyId, WalletUiTestTags.SettingsKeyIdCopy, stringResource(Res.string.settings_copy_key_id), stringResource(Res.string.settings_key_id_copied))
                                    SettingsCopyRow(stringResource(Res.string.settings_public_key), (currentState.session as? WalletSessionState.Ready)?.publicJwk,
                                        WalletUiTestTags.SettingsPublicJwk, WalletUiTestTags.SettingsPublicJwkCopy,
                                        stringResource(Res.string.settings_copy_public_key), stringResource(Res.string.settings_public_key_copied),
                                        disclosureLabels = stringResource(Res.string.settings_show_public_key) to stringResource(Res.string.settings_hide_public_key), formatJson = true)
                                }
                                SettingsDestination.Nearby -> {
                                    onProximityApprovalModeChange?.let { onChange ->
                                        WalletSection(stringResource(Res.string.settings_approval)) {
                                            ProximityApprovalModeChoice(currentState.proximityApprovalMode, onChange)
                                        }
                                    }
                                    WalletSection {
                                        WalletNavigationRow(stringResource(Res.string.settings_connection),
                                            { open(SettingsDestination.Connection) }, Modifier.testTag(WalletUiTestTags.SettingsConnectionMethod), summary = stringResource(currentState.proximityTransportProfile.titleResource),
                                            icon = { SettingsSymbol(Res.drawable.settings_connection) })
                                        if (readerTrustSettingsContent != null) {
                                            SettingsDivider()
                                            WalletNavigationRow(stringResource(Res.string.settings_reader_authentication),
                                                { open(SettingsDestination.ReaderAuthentication) },
                                                Modifier.testTag(WalletUiTestTags.SettingsReaderAuthentication),
                                                summary = currentReaderPolicy ?: stringResource(Res.string.settings_reader_subtitle),
                                                icon = { SettingsSymbol(Res.drawable.settings_shield) })
                                        }
                                    }
                                }
                                SettingsDestination.Connection -> Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                                    val profiles = WalletDemoProximityTransportProfile.entries
                                    for (group in listOf(profiles.take(3), profiles.drop(3))) {
                                        WalletSection(title = if (group == profiles.take(3)) null else stringResource(Res.string.settings_provisional)) {
                                            group.forEachIndexed { index, profile ->
                                                if (index > 0) SettingsDivider()
                                                SettingsChoiceRow(stringResource(profile.titleResource), stringResource(profile.descriptionResource),
                                                    profile == currentState.proximityTransportProfile, { onProximityTransportProfileChange?.invoke(profile) },
                                                    Modifier.testTag(profile.settingsTag))
                                            }
                                        }
                                    }
                                    SettingsNotice(stringResource(Res.string.settings_connection_footer))
                                }
                                SettingsDestination.ReaderAuthentication -> readerTrustSettingsContent?.invoke()
                                SettingsDestination.Server -> serverSettingsContent?.invoke()
                                SettingsDestination.CredentialStatus -> CredentialStatusSettings(custodial = onSignOut != null)
                                SettingsDestination.DigitalCredentialsApi -> if (supportsPickerReviewOverride) {
                                    WalletSection(footer = stringResource(Res.string.settings_review_description_android)) {
                                        SettingsToggleRow(stringResource(Res.string.settings_skip_review_android), !currentState.showDcApiPresentationPreview,
                                            { skipReview -> onShowDcApiPresentationPreviewChange(!skipReview) },
                                            Modifier.testTag(WalletUiTestTags.SettingsShowDcApiPreview))
                                    }
                                }
                            }
                        }
                        if (destination == SettingsDestination.CredentialStatus && destination == path.last() &&
                            onDismissStatusMessage != null
                        ) {
                            currentState.credentialStatusNotice?.let { message ->
                                WalletFooter(feedback = { CredentialStatusMessage(message, onDismissStatusMessage) })
                            }
                        }
                    }
                }
            }
        }
    }
    deleteRecovery?.let { id ->
        AlertDialog(onDismissRequest = { deleteRecovery = null }, title = { Text(stringResource(Res.string.settings_delete_backup_question)) },
            text = { Text(stringResource(Res.string.settings_delete_backup_notice,
                (currentState.identityDetails as? WalletDemoIdentityDetailsState.Available)?.details?.choices?.find { it.id == id }?.detail ?: "the backup provider")) },
            confirmButton = { TextButton(onClick = { deleteRecovery = null; onIdentityAction(id) }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(Res.string.settings_delete_backup)) } },
            dismissButton = { TextButton(onClick = { deleteRecovery = null }) { Text(stringResource(Res.string.settings_cancel)) } })
    }
    currentState.pendingSigningProtectionChange?.let { target ->
        AlertDialog(onDismissRequest = onCancelSigningProtectionChange, title = { Text("Change signing protection?") },
            text = { Text("Changing to ${target.title().lowercase()} creates a new wallet key. Your current credentials will be removed and must be issued again.") },
            confirmButton = { TextButton(onConfirmSigningProtectionChange, Modifier.testTag(WalletUiTestTags.SigningProtectionConfirm), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Create new wallet") } },
            dismissButton = { TextButton(onCancelSigningProtectionChange) { Text(stringResource(Res.string.settings_cancel)) } })
    }
    if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false },
        title = { Text(stringResource(Res.string.settings_reset_question)) }, text = { Text(resetWalletDescription ?: stringResource(Res.string.settings_reset_description)) },
        confirmButton = { TextButton({ confirmReset = false; onResetWallet() }, Modifier.testTag(WalletUiTestTags.SettingsResetConfirm), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(Res.string.settings_reset)) } },
        dismissButton = { TextButton({ confirmReset = false }) { Text(stringResource(Res.string.settings_cancel)) } })
}

private val WalletDemoProximityTransportProfile.titleResource: StringResource get() = when (this) {
    WalletDemoProximityTransportProfile.Default -> Res.string.settings_automatic
    WalletDemoProximityTransportProfile.Bluetooth -> Res.string.settings_bluetooth
    WalletDemoProximityTransportProfile.WifiAware -> Res.string.settings_wifi_aware
    WalletDemoProximityTransportProfile.ProvisionalNfcV2Hybrid -> Res.string.settings_nfc_bluetooth
    WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct -> Res.string.settings_nfc_direct
    WalletDemoProximityTransportProfile.ProvisionalNfcV2WifiAware -> Res.string.settings_nfc_wifi
}
private val WalletDemoProximityTransportProfile.descriptionResource: StringResource get() = when (this) {
    WalletDemoProximityTransportProfile.Default -> Res.string.settings_automatic_detail
    WalletDemoProximityTransportProfile.Bluetooth -> Res.string.settings_bluetooth_detail
    WalletDemoProximityTransportProfile.WifiAware -> Res.string.settings_wifi_detail
    WalletDemoProximityTransportProfile.ProvisionalNfcV2Hybrid -> Res.string.settings_nfc_bluetooth_detail
    WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct -> Res.string.settings_nfc_direct_detail
    WalletDemoProximityTransportProfile.ProvisionalNfcV2WifiAware -> Res.string.settings_nfc_wifi_detail
}
private val WalletDemoProximityTransportProfile.settingsTag: String get() = when (this) {
    WalletDemoProximityTransportProfile.Default -> WalletUiTestTags.SettingsProximityDefault
    WalletDemoProximityTransportProfile.ProvisionalNfcV2Hybrid -> WalletUiTestTags.SettingsProximityNfcV2Hybrid
    WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct -> WalletUiTestTags.SettingsProximityNfcV2Direct
    else -> "wallet.settingsProximity$name"
}
