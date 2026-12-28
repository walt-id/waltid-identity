package id.walt.walletdemo.compose.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.StateRestorationTester
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTextInput
import id.walt.walletdemo.compose.logic.InMemoryDemoPinStore
import id.walt.walletdemo.compose.logic.WalletDemoController
import id.walt.walletdemo.compose.logic.WalletSessionState
import id.walt.walletdemo.compose.logic.WalletDemoProviderChoice
import id.walt.walletdemo.compose.logic.WalletDemoProviderDescriptor
import id.walt.walletdemo.compose.logic.WalletDemoProviderDraft
import id.walt.walletdemo.compose.logic.WalletDemoProviderSetup
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import id.walt.walletdemo.compose.logic.WalletDemoIdentitySetup
import id.walt.walletdemo.compose.logic.WalletDemoKeyChoice
import id.walt.walletdemo.compose.logic.WalletDemoKeySetupOption
import id.walt.walletdemo.compose.logic.WalletDemoIdentityDetails
import id.walt.walletdemo.compose.logic.WalletDemoIdentityDetailsState
import id.walt.walletdemo.compose.logic.WalletDemoUiState
import id.walt.walletdemo.compose.logic.DemoBiometricAvailability
import id.walt.walletdemo.compose.logic.DemoBiometricKind
import id.walt.walletdemo.compose.ui.screens.WalletProviderSetupScreen
import id.walt.walletdemo.compose.ui.screens.WalletScreen
import id.walt.walletdemo.compose.ui.screens.SettingsScreen
import id.walt.walletdemo.compose.ui.screens.IdentitySetupScreen
import kotlin.test.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeySetupNavigationAndroidTest {
    @Test
    fun providerBackReturnsOneLevelAndDiscardsOnlyThePageBeingLeft() = runAndroidComposeUiTest<ComponentActivity> {
        fun choice(id: String) = WalletDemoKeyChoice(id, id, "Details for $id")
        val option = WalletDemoKeySetupOption("create", choice("new"), choice("native"), choice("none"))
        val preset = WalletDemoProviderDescriptor("Test Provider", "https://provider.example", "org.demo.provider")
        setContent {
            IdentitySetupScreen(WalletDemoIdentitySetup.Choose(listOf(option)), null, { _, _ -> error("Unexpected creation") },
                {}, {}, {}, providerSetup = WalletDemoProviderSetup(preset), onEditProvider = { error("Unexpected save") })
        }
        fun systemBack() = runOnUiThread { requireNotNull(activity).onBackPressedDispatcher.onBackPressed() }
        fun buttonBack() { onNodeWithTag("wallet.provider.back").performScrollToContent(this).performClick() }
        for (back in listOf(::systemBack, ::buttonBack)) {
            onNodeWithTag("wallet.keySetupEdit.Provider").performScrollToContent(this).performClick()
            onNodeWithTag("wallet.provider.none").assertIsSelected()
            onNodeWithTag("wallet.provider.configured").performClick()
            onNodeWithTag("wallet.provider.add").performSemanticsAction(SemanticsActions.OnClick)
            onNodeWithTag("wallet.provider.name").performScrollToContent(this).performTextInput("Discard me")
            back()
            onNodeWithTag("wallet.provider.configured").performScrollToContent(this).assertIsSelected()
            back()
            onNodeWithTag("wallet.keySetupEdit.Provider").assertTextContains("No Wallet Provider")
        }
    }

    @Test
    fun cancelledPendingSetupRequiresFreshSessionConfirmation() = runAndroidComposeUiTest<ComponentActivity> {
        fun choice(id: String) = WalletDemoKeyChoice(id, id, "Details for $id")
        val selection = WalletDemoIdentitySetup.Choose(listOf(
            WalletDemoKeySetupOption("create", choice("new"), choice("native"), choice("none"))))
        val setup = mutableStateOf<WalletDemoIdentitySetup>(selection)
        var submitted: String? = null
        val preset = WalletDemoProviderDescriptor("Example", "https://provider.example", "org.demo.provider")
        setContent {
            IdentitySetupScreen(setup.value, null, { _, draft ->
                submitted = draft.bearerToken
                setup.value = WalletDemoIdentitySetup.Pending("key", "Retry", true)
            }, {}, { setup.value = selection }, {}, providerSetup = WalletDemoProviderSetup(preset))
        }
        onNodeWithTag("wallet.keySetupEdit.Provider").performScrollToContent(this).performClick()
        onNodeWithTag("wallet.provider.configured").performClick()
        onNodeWithTag("wallet.provider.session").performTextInput("temporary")
        onNodeWithTag("wallet.provider.continue").performClick()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).performClick()
        kotlin.test.assertEquals("temporary", submitted)
        onNodeWithText("Cancel pending setup").performClick()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsNotEnabled()
        onNodeWithTag("wallet.keySetupEdit.Provider").performScrollToContent(this).performClick()
        onNodeWithTag("wallet.provider.continue").performClick()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).performClick()
        kotlin.test.assertEquals("", submitted)
    }

    @Test
    fun repairCanOptOutAfterAFailedSave() = checkRepair(replace = false)

    @Test
    fun repairCanConfirmAReplacement() = checkRepair(replace = true)

    private fun checkRepair(replace: Boolean) = runAndroidComposeUiTest<ComponentActivity> {
        val preset = WalletDemoProviderDescriptor("Example", "https://provider.example", "org.demo.provider")
        val state = mutableStateOf(WalletDemoUiState(walletProviderSetup = WalletDemoProviderSetup(preset)))
        var allowSave = replace
        setContent {
            SettingsScreen(
                state = state.value,
                onShowDcApiPresentationPreviewChange = {}, onProximityTransportProfileChange = null,
                onBack = {}, onIdentityAction = {}, onRefreshIdentityDetails = {}, onLock = {}, onResetWallet = {},
                onRequestSigningProtectionChange = {}, onConfirmSigningProtectionChange = {}, onCancelSigningProtectionChange = {},
                onRepairProvider = { draft ->
                    val expected = if (replace) WalletDemoProviderChoice.Preset(preset.id) else WalletDemoProviderChoice.None
                    check(draft.choice == expected)
                    if (allowSave) state.value = state.value.copy(walletProviderSetup = null, walletProvider = preset.takeIf { replace })
                    allowSave
                },
            )
        }
        onNodeWithTag("wallet.settings.provider").performScrollToContent(this).performClick()
        onNodeWithText("Choose a Wallet Provider").performClick()
        val save = onNodeWithTag("wallet.provider.continue")
        if (replace) {
            onNodeWithTag("wallet.provider.configured").performClick()
        } else {
            save.performClick()
            onNodeWithText("Could not save", substring = true).assertExists()
            allowSave = true
        }
        save.performClick()
        save.assertDoesNotExist()
        onNodeWithText("Signing key").assertExists()
        val row = onNodeWithTag("wallet.settings.provider")
        if (replace) row.assertTextContains(preset.displayName) else row.assertDoesNotExist()
    }

    @Test
    fun editingCustomProviderRetainsSessionOnlyForTheSameDestination() = runAndroidComposeUiTest<ComponentActivity> {
        val provider = WalletDemoProviderDescriptor("Example", "https://provider.example", "org.demo.provider")
        val draft = mutableStateOf(WalletDemoProviderDraft(WalletDemoProviderChoice.Custom(provider), "temporary"))
        setContent {
            WalletProviderSetupScreen(WalletDemoProviderSetup(null), draft.value, {}) {
                draft.value = it
                true
            }
        }
        onNodeWithTag("wallet.provider.edit").performScrollToContent(this).performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithTag("wallet.provider.name").performTextReplacement("Renamed")
        onNodeWithTag("wallet.provider.saveCustom").performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        kotlin.test.assertEquals(WalletDemoProviderChoice.Custom(provider.copy(displayName = "Renamed")), draft.value.choice)
        kotlin.test.assertEquals("temporary", draft.value.bearerToken)
        onNodeWithTag("wallet.provider.service").performTextReplacement("org.other.provider")
        onNodeWithTag("wallet.provider.saveCustom").performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        kotlin.test.assertEquals("", draft.value.bearerToken)
    }

    @Test
    fun restoredSummaryRequiresConfirmationAfterLosingAnUnsavedSession() = runAndroidComposeUiTest<ComponentActivity> {
        fun choice(id: String) = WalletDemoKeyChoice(id, id, "Details for $id")
        val option = WalletDemoKeySetupOption("create", choice("new"), choice("native"), choice("none"))
        val preset = WalletDemoProviderDescriptor("Test Provider", "https://provider.example", "org.demo.provider")
        var submitted: WalletDemoProviderDraft? = null
        val restoration = StateRestorationTester(this)
        restoration.setContent {
            IdentitySetupScreen(WalletDemoIdentitySetup.Choose(listOf(option)), null, { _, draft -> submitted = draft },
                {}, {}, {}, providerSetup = WalletDemoProviderSetup(preset))
        }
        onNodeWithTag("wallet.keySetupEdit.Provider").performScrollToContent(this).performClick()
        onNodeWithTag("wallet.provider.configured").performClick()
        onNodeWithTag("wallet.provider.session").performTextInput("test-session")
        onNodeWithTag("wallet.provider.continue").performClick()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).performClick()
        kotlin.test.assertEquals("test-session", submitted?.bearerToken)
        submitted = null
        restoration.emulateSaveAndRestore()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsNotEnabled()
        onNodeWithTag("wallet.keySetupEdit.Provider").assertTextContains(preset.displayName).performScrollToContent(this).performClick()
        onNodeWithTag("wallet.provider.continue").performClick()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsEnabled().performClick()
        kotlin.test.assertEquals(WalletDemoProviderChoice.Preset(preset.id), submitted?.choice)
        kotlin.test.assertEquals("", submitted?.bearerToken)
    }

    @Test
    fun unavailableDefaultCannotCreateUntilApprovalIsExplicitlyChanged() = runAndroidComposeUiTest<ComponentActivity> {
        fun choice(id: String) = WalletDemoKeyChoice(id, id, "Details for $id")
        val biometric = choice("Biometric signing")
        val unprotected = WalletDemoKeySetupOption("none-handle", choice("new"), choice("native"), choice("No biometric signing"))
        val setup = mutableStateOf(WalletDemoIdentitySetup.Choose(listOf(unprotected), preferredApproval = biometric))
        var submitted: String? = null
        val restoration = StateRestorationTester(this)
        restoration.setContent { IdentitySetupScreen(setup.value, null, { id, _ -> submitted = id }, {}, {}, {},
            biometricAvailability = DemoBiometricAvailability.Unavailable, biometricKind = DemoBiometricKind.FaceId) }
        onNodeWithTag("wallet.keySetupEdit.Approval").assertTextContains(biometric.title)
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsNotEnabled()
        onNodeWithText("Face ID is unavailable. Check this app’s Face ID access in Settings.").assertIsDisplayed()
        onNodeWithTag("wallet.biometricOpenSettings").assertIsDisplayed()
        restoration.emulateSaveAndRestore()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsNotEnabled()
        onNodeWithTag("wallet.keySetupEdit.Approval").performScrollToContent(this).performClick()
        onNodeWithTag(WalletUiTestTags.keySetupChoice("Approval", 0)).performScrollToContent(this).performClick()
        onNodeWithText("Done").performClick()
        restoration.emulateSaveAndRestore()
        onNodeWithTag("wallet.keySetupEdit.Approval").assertTextContains(unprotected.approval.title)
        onNodeWithTag("wallet.biometricOpenSettings").assertDoesNotExist()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsEnabled().performClick()
        kotlin.test.assertEquals("none-handle", submitted)
    }

    @Test
    fun availabilityAndStorageChangesPreserveIntendedApproval() = runAndroidComposeUiTest<ComponentActivity> {
        fun choice(id: String) = WalletDemoKeyChoice(id, id, "Details for $id")
        val protected = WalletDemoKeySetupOption("protected", choice("new"), choice("native"), choice("biometric"))
        val plain = protected.copy(id = "plain", approval = choice("none"))
        val database = plain.copy(id = "database", storage = choice("database"))
        val setup = mutableStateOf(WalletDemoIdentitySetup.Choose(listOf(plain, database), preferredApproval = protected.approval))
        val availability = mutableStateOf(DemoBiometricAvailability.Unavailable)
        var submitted: String? = null
        setContent { IdentitySetupScreen(setup.value, null, { id, _ -> submitted = id }, {}, {}, {}, biometricAvailability = availability.value) }
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsNotEnabled()
        runOnUiThread {
            setup.value = setup.value.copy(options = listOf(protected, plain, database))
            availability.value = DemoBiometricAvailability.Available
        }
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsEnabled()
        onNodeWithTag("wallet.keySetupEdit.Storage").performClick()
        onNodeWithTag(WalletUiTestTags.keySetupChoice("Storage", 1)).performScrollToContent(this).performClick()
        onNodeWithText("Done").performClick()
        onNodeWithTag("wallet.keySetupEdit.Approval").assertTextContains("biometric")
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsNotEnabled()
        kotlin.test.assertNull(submitted)
        onNodeWithTag("wallet.keySetupEdit.Storage").performClick()
        onNodeWithTag(WalletUiTestTags.keySetupChoice("Storage", 0)).performScrollToContent(this).performClick()
        onNodeWithText("Done").performClick()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).assertIsEnabled().performClick()
        kotlin.test.assertEquals("protected", submitted)
    }

    @Test
    fun settingsDoNotOfferLegacySigningControlsWhileDetailsLoadOrFail() = runAndroidComposeUiTest<ComponentActivity> {
        val state = mutableStateOf(WalletDemoUiState())
        setContent {
            SettingsScreen(
                state = state.value,
                onShowDcApiPresentationPreviewChange = {},
                onProximityTransportProfileChange = null,
                onBack = {},
                onIdentityAction = {},
                onRefreshIdentityDetails = {},
                onLock = {},
                onResetWallet = {},
                onRequestSigningProtectionChange = {},
                onConfirmSigningProtectionChange = {},
                onCancelSigningProtectionChange = {},
            )
        }
        onNodeWithText("Signing key").performClick()
        onAllNodesWithText("Signing protection").assertCountEquals(0)
        runOnUiThread {
            state.value = state.value.copy(identityDetails = WalletDemoIdentityDetailsState.Failed("Provider unavailable"))
        }
        onNodeWithText("Provider unavailable").performScrollToContent(this).assertIsDisplayed()
        onAllNodesWithText("Signing protection").assertCountEquals(0)
        runOnUiThread {
            state.value = state.value.copy(identityDetails = WalletDemoIdentityDetailsState.Available(
                WalletDemoIdentityDetails("Hardware", "Generated", "No signing prompt", "No backup", emptyList(),
                    earlierRecovery = listOf("Deletion at Example is uncertain."))))
        }
        onAllNodesWithText("Deletion at Example is uncertain.").assertCountEquals(0)
        onNodeWithText("Backup details").performScrollToContent(this).performClick()
        onNodeWithText("Deletion at Example is uncertain.").performScrollToContent(this).assertIsDisplayed()
        onNodeWithText("Key storage").performScrollToContent(this).assertIsDisplayed()
        onNodeWithText("Unknown").performScrollToContent(this).assertIsDisplayed()
        onAllNodesWithText("Changing signing protection creates a new wallet key.").assertCountEquals(0)
        runOnUiThread {
            state.value = state.value.copy(identityDetails = WalletDemoIdentityDetailsState.Unsupported)
        }
        onNodeWithText("Signing protection").performScrollToContent(this).assertIsDisplayed()
    }

    @Test
    fun pinFreeSettingsKeepAccountActionsAndHideDeviceControls() = runAndroidComposeUiTest<ComponentActivity> {
        var signedOut = false
        var reset = false
        setContent {
            SettingsScreen(
                state = WalletDemoUiState(pinLockEnabled = false, identityDetails = WalletDemoIdentityDetailsState.Unsupported),
                onShowDcApiPresentationPreviewChange = {},
                onProximityTransportProfileChange = null,
                onBack = {},
                onIdentityAction = {},
                onRefreshIdentityDetails = {},
                onLock = { error("PIN-free wallets must not expose Lock") },
                onResetWallet = { reset = true },
                onRequestSigningProtectionChange = {},
                onConfirmSigningProtectionChange = {},
                onCancelSigningProtectionChange = {},
                onSignOut = { signedOut = true },
                resetWalletDescription = "Delete the current server wallet and create an empty wallet.",
            )
        }
        for (tag in listOf(WalletUiTestTags.SettingsLock, WalletUiTestTags.SettingsSigningKey,
            WalletUiTestTags.SettingsCredentialSharing, WalletUiTestTags.SettingsDigitalCredentialsApi)) {
            onAllNodesWithTag(tag).assertCountEquals(0)
        }
        onNodeWithTag(WalletUiTestTags.SettingsTechnicalDetails).performClick()
        onNodeWithTag(WalletUiTestTags.SettingsBack).performClick()
        onNodeWithTag(WalletUiTestTags.SettingsSignOut).performScrollToContent(this).performClick()
        kotlin.test.assertTrue(signedOut)
        onNodeWithTag(WalletUiTestTags.SettingsReset).performScrollToContent(this).performClick()
        kotlin.test.assertFalse(reset)
        onNodeWithText("Delete the current server wallet and create an empty wallet.").assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.SettingsResetConfirm).performClick()
        kotlin.test.assertTrue(reset)
    }

    @Test
    fun settingsRestoresNestedDestinationAndShowsLivePreferenceAndOperationErrors() = runAndroidComposeUiTest<ComponentActivity> {
        val state = mutableStateOf(WalletDemoUiState(identityDetails = WalletDemoIdentityDetailsState.Available(
            WalletDemoIdentityDetails("Native", "Generated", "None", "No backup", emptyList()))))
        var exited = false
        val restoration = StateRestorationTester(this)
        restoration.setContent {
            SettingsScreen(state.value, { state.value = state.value.copy(showDcApiPresentationPreview = it) },
                { state.value = state.value.copy(proximityTransportProfile = it) }, { exited = true }, {}, {}, {}, {}, {}, {}, {},
                readerTrustSettingsContent = { androidx.compose.material3.Text("Reader trust editor") })
        }
        onAllNodesWithText("Wallet actions").assertCountEquals(0)
        onAllNodesWithTag(WalletUiTestTags.SettingsReaderAuthentication).assertCountEquals(0)
        onNodeWithTag(WalletUiTestTags.SettingsProximityPresentation).performScrollToContent(this).performClick()
        onNodeWithTag(WalletUiTestTags.SettingsReaderAuthentication).performScrollToContent(this).performClick()
        restoration.emulateSaveAndRestore()
        onNodeWithText("Reader trust editor").assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.SettingsBack).performClick()
        onNodeWithText("Connection method").performScrollToContent(this).assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.SettingsBack).performClick()
        onNodeWithText("Developer settings").performScrollToContent(this).performClick()
        onNodeWithTag(WalletUiTestTags.SettingsShowDcApiPreview).assertIsOff().performClick().assertIsOn()
        restoration.emulateSaveAndRestore()
        onNodeWithTag(WalletUiTestTags.SettingsShowDcApiPreview).assertIsOn()
        onNodeWithText("without another review", substring = true).assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.SettingsBack).performClick()
        onNodeWithText("Developer settings").performScrollToContent(this).assertIsDisplayed()
        onNodeWithText("Signing key").performScrollToContent(this).performClick()
        runOnUiThread { state.value = state.value.copy(identityError = "Backup provider unavailable") }
        onNodeWithText("Backup provider unavailable").performScrollToContent(this).assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.SettingsBack).performClick()
        onNodeWithTag(WalletUiTestTags.SettingsLock).performScrollToContent(this).assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.SettingsReset).performScrollToContent(this).assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.SettingsBack).performClick()
        kotlin.test.assertTrue(exited)
    }

    @Test
    fun pendingConflictExplainsCancellationWithoutOfferingBlindRetry() = runAndroidComposeUiTest<ComponentActivity> {
        var cancelled = false
        setContent {
            IdentitySetupScreen(WalletDemoIdentitySetup.Pending("pending", "A different backup uses this identifier.", false),
                null, { _, _ -> }, {}, { cancelled = it == "pending" }, {})
        }
        onNodeWithText("A different backup uses this identifier.").assertIsDisplayed()
        onAllNodesWithText("Retry setup").assertCountEquals(0)
        onNodeWithText("Cancel pending setup").performClick()
        kotlin.test.assertTrue(cancelled)
    }

    @Test
    fun activeKeyShowsProviderFailuresWithRefreshInProtectionSettings() = runAndroidComposeUiTest<ComponentActivity> {
        var refreshed = false
        val state = WalletDemoUiState(identityDetails = WalletDemoIdentityDetailsState.Available(
            WalletDemoIdentityDetails("Android Keystore", "Imported", "No signing prompt", "Saved locally", emptyList(),
                protection = "StrongBox", providerFailures = listOf("Backup provider requires sign-in."))))
        setContent { SettingsScreen(
                state = state,
                onShowDcApiPresentationPreviewChange = {},
                onProximityTransportProfileChange = null,
                onBack = {},
                onIdentityAction = {},
                onRefreshIdentityDetails = { refreshed = true },
                onLock = {},
                onResetWallet = {},
                onRequestSigningProtectionChange = {},
                onConfirmSigningProtectionChange = {},
                onCancelSigningProtectionChange = {},
            ) }
        onNodeWithText("Signing key").performClick()
        onNodeWithText("StrongBox").performScrollToContent(this).assertIsDisplayed()
        onNodeWithText("Backup provider requires sign-in.").performScrollToContent(this).assertIsDisplayed()
        onNodeWithText("Check again").performScrollToContent(this).performClick()
        kotlin.test.assertTrue(refreshed)
        onNodeWithTag(WalletUiTestTags.SettingsBack).performClick()
        onNodeWithText("Technical details").assertIsDisplayed()
    }

    @Test
    fun returningFromImportPreservesTheSelectedRecoveryKey() = runAndroidComposeUiTest<ComponentActivity> {
        fun choice(id: String) = WalletDemoKeyChoice(id, id, "Details for $id")
        fun option(id: String) = WalletDemoKeySetupOption(id, choice(id), choice("native"), choice("none"), restoring = id.startsWith("restore:"))
        val setup = WalletDemoIdentitySetup.Choose(listOf(option("new"), option("restore:prior")))
        val state = WalletDemoUiState(session = WalletSessionState.IdentitySetup(setup))
        val controller = WalletDemoController(WalletUiTestWallet(), InMemoryDemoPinStore())
        setContent {
            CompositionLocalProvider(LocalWalletMigration provides { _, close ->
                Button(onClick = close) { Text("Cancel import") }
            }) { WalletScreen(controller, state) }
        }
        onNodeWithTag("wallet.keySetupEdit.Recovery").performClick()
        onNodeWithTag(WalletUiTestTags.keySetupChoice("Recovery", 1)).performScrollToContent(this).performClick()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).performClick()
        onNodeWithTag("wallet.keySetupEdit.Recovery").assertTextContains("restore:prior")
        onNodeWithTag("wallet.onboardingImport").performScrollToContent(this).performClick()
        onNodeWithText("Cancel import").performClick()
        onNodeWithTag("wallet.onboardingImport").assertTextContains("Choose an encrypted file")
        onNodeWithTag("wallet.keySetupEdit.Recovery").assertTextContains("restore:prior")
        onNodeWithText("Restore signing key").assertIsEnabled()
    }

    @Test
    fun importSummaryReflectsTheLastConfirmedRestore() = runAndroidComposeUiTest<ComponentActivity> {
        val restoration = StateRestorationTester(this)
        var result: WalletImportSummary? = null
        restoration.setContent {
            IdentitySetupScreen(WalletDemoIdentitySetup.Choose(emptyList()), null, { _, _ -> }, {}, {}, {},
                migration = { onRestored, close ->
                    Button(onClick = {
                        result?.let(requireNotNull(onRestored))
                        close()
                    }) { Text("Return") }
                })
        }
        val row = onNodeWithTag("wallet.onboardingImport")
        fun finish(summary: WalletImportSummary?, expected: String) {
            result = summary
            row.performScrollToContent(this).performClick()
            onNodeWithText("Return").performClick()
            row.assertTextContains(expected)
        }
        row.assertTextContains("Choose an encrypted file")
        finish(WalletImportSummary(1, 0, null), "1 credential restored")
        finish(WalletImportSummary(2, 0, 2), "2 credentials restored · 2 transactions added")
        finish(WalletImportSummary(0, 1, null), "1 awaiting reissuance")
        finish(WalletImportSummary(0, 0, 0), "No new transactions")
        finish(WalletImportSummary(0, 0, null), "No new credentials restored")
        finish(WalletImportSummary(1, 2, 1), "1 restored · 2 awaiting reissuance · 1 transaction added")
        restoration.emulateSaveAndRestore()
        finish(null, "1 restored · 2 awaiting reissuance · 1 transaction added")
    }

    @Test
    fun emptyOptionsStillAllowRefreshAndImport() = runAndroidComposeUiTest<ComponentActivity> {
        var refreshed = false
        setContent {
            IdentitySetupScreen(WalletDemoIdentitySetup.Choose(emptyList(), recoveryUnavailableReasons = listOf("Sign in to your backup provider.")),
                null, { _, _ -> }, {}, {}, { refreshed = true },
                migration = { onRestored, _ -> if (onRestored != null) Text("Choose file") })
        }
        onNodeWithText("Sign in to your backup provider.").assertIsDisplayed()
        onAllNodesWithText("Check again").assertCountEquals(0)
        onNodeWithText("Try again").performClick()
        kotlin.test.assertTrue(refreshed)
        onAllNodesWithText("Continue").assertCountEquals(0)
        onNodeWithTag("wallet.onboardingImport").performScrollToContent(this).performClick()
        onNodeWithText("Choose file").assertIsDisplayed()
    }

    @Test
    fun unavailableCloudShowsReasonAndRetryWithoutHidingTransfer() = runAndroidComposeUiTest<ComponentActivity> {
        fun choice(id: String) = WalletDemoKeyChoice(id, id, "Details for $id")
        val option = WalletDemoKeySetupOption("transfer", choice("Prepare device transfer"), choice("native"), choice("none"))
        val setup = mutableStateOf(WalletDemoIdentitySetup.Choose(listOf(option),
            recoveryUnavailableReasons = listOf("Encrypted cloud backup: Google reports encryption unavailable.")))
        var refreshed = false
        val warning = mutableStateOf<String?>("Key options unavailable")
        setContent { IdentitySetupScreen(setup.value, warning.value, { _, _ -> }, {}, {}, {
            refreshed = true
            warning.value = null
            setup.value = setup.value.copy(recoveryUnavailableReasons = emptyList())
        }) }
        onAllNodesWithText("Try again").assertCountEquals(1)
        onAllNodesWithText("Check again").assertCountEquals(0)
        onNodeWithTag("wallet.keySetupEdit.Recovery").performClick()
        onAllNodesWithText("Key options unavailable").assertCountEquals(0)
        onAllNodesWithText("Try again").assertCountEquals(0)
        onNodeWithText("Encrypted cloud backup: Google reports encryption unavailable.").performScrollToContent(this).assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.keySetupChoice("Recovery", 0)).assertIsDisplayed()
        onNodeWithText("Check again").performScrollToContent(this).performClick()
        kotlin.test.assertTrue(refreshed)
        onAllNodesWithText("Try again").assertCountEquals(0)
        onNodeWithTag(WalletUiTestTags.keySetupChoice("Recovery", 0)).assertIsDisplayed()
        onNodeWithText("Done").performClick()
        onNodeWithText("Create signing key").assertIsDisplayed()
    }

    @Test
    fun systemBackAndRefreshedHandlesKeepTheSelectedConfiguration() = runAndroidComposeUiTest<ComponentActivity> {
        fun choice(id: String) = WalletDemoKeyChoice(id, id, "Details for $id")
        val options = listOf("native", "database").map { storage ->
            WalletDemoKeySetupOption(storage, choice("backup"), choice(storage), choice("none"))
        }
        val setup = mutableStateOf(WalletDemoIdentitySetup.Choose(options))
        var submitted: String? = null
        val restoration = StateRestorationTester(this)
        restoration.setContent { IdentitySetupScreen(setup.value, null, { id, _ -> submitted = id }, {}, {}, {}) }
        onNodeWithTag("wallet.keySetupEdit.Storage").performClick()
        onNodeWithTag(WalletUiTestTags.keySetupChoice("Storage", 1)).performScrollToContent(this).performClick()
        kotlin.test.assertNull(submitted)
        runOnUiThread { setup.value = WalletDemoIdentitySetup.Choose(options.map { it.copy(id = "refreshed-${it.id}") }) }
        restoration.emulateSaveAndRestore()
        onNodeWithTag(WalletUiTestTags.keySetupChoice("Storage", 1)).assertIsSelected()
        runOnUiThread { requireNotNull(activity).onBackPressedDispatcher.onBackPressed() }
        onNodeWithTag("wallet.keySetupEdit.Storage").assertTextContains("database")
        kotlin.test.assertNull(submitted)
        restoration.emulateSaveAndRestore()
        onNodeWithTag(WalletUiTestTags.KeySetupContinue).performClick()
        kotlin.test.assertEquals("refreshed-database", submitted)
        onNodeWithTag("wallet.keySetupEdit.Storage").performClick()
        runOnUiThread { setup.value = WalletDemoIdentitySetup.Choose(options.take(1)) }
        onNodeWithTag("wallet.keySetupEdit.Storage").assertTextContains("native")
        onAllNodesWithTag(WalletUiTestTags.keySetupChoice("Storage", 1)).assertCountEquals(0)
        runOnUiThread { setup.value = WalletDemoIdentitySetup.Choose(options) }
        onNodeWithTag("wallet.keySetupEdit.Storage").performClick()
        onNodeWithTag(WalletUiTestTags.keySetupChoice("Storage", 0)).assertIsSelected()
    }
}
