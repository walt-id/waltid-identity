package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.issuance.KeyAttestationDecision
import id.walt.wallet2.walletprovider.EnterpriseDemoWalletProvider
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DemoWalletProviderDefaultsTest {
    @Test
    fun providerPortsAreValidatedOnEntryAndRestore() {
        fun config(port: String) = DemoWalletConfig(walletProviderDisplayName = "Demo",
            walletProviderBaseUrl = "https://provider.example$port", walletProviderServicePath = "org.demo.wallet")
        for (port in listOf("", ":1", ":443", ":65535")) assertNotNull(config(port).walletProviderPreset)
        for (port in listOf(":", ":0", ":65536", ":99999")) assertNull(config(port).walletProviderPreset)

        var record: String? = null
        val preferences = WalletDemoProviderPreferences(null, { record }, { record = it })
        preferences.stage(WalletDemoProviderChoice.Custom(assertNotNull(config(":65535").walletProviderPreset)), "")
        preferences.finishSetup()
        record = record!!.replace(":65535", ":65536")
        assertTrue(preferences.needsRepair(preferences.load()))
        assertFailsWith<IllegalStateException> { preferences.providerForIssuance() }
        preferences.repair(WalletDemoProviderChoice.None, "")
        assertNull(preferences.providerForIssuance())
    }

    @Test
    fun presetsRequireAllThreeExplicitFields() {
        val full = DemoWalletConfig(walletProviderDisplayName = "Provider", walletProviderBaseUrl = "https://provider.example",
            walletProviderServicePath = "org.demo.wallet-provider")
        assertFalse(DemoWalletConfig().invalidWalletProviderPreset)
        for (partial in listOf(full.copy(walletProviderDisplayName = ""), full.copy(walletProviderBaseUrl = ""),
            full.copy(walletProviderServicePath = ""), full.copy(walletProviderServicePath = "invalid"))) {
            assertNull(partial.walletProviderPreset)
            kotlin.test.assertTrue(partial.invalidWalletProviderPreset)
        }
    }

    @Test
    fun failedSessionWriteRestoresAnEditableChoiceWithoutActivatingIt() {
        val provider = WalletDemoProviderDescriptor("Demo", "https://provider.example", "org.demo.wallet")
        val choice = WalletDemoProviderChoice.Custom(provider)
        var record: String? = null
        fun store() = WalletDemoProviderPreferences(null, { record }, { record = it },
            writeSession = { check(it == null) })
        store().edit(choice)
        assertEquals(choice, store().setup(store().load()).draft)
        assertFailsWith<IllegalStateException> { store().stage(choice, "unavailable") }
        store().finishSetup()
        assertFailsWith<IllegalStateException> { store().providerForIssuance() }
        store().stage(WalletDemoProviderChoice.None, "")
        store().finishSetup()
        assertNull(store().providerForIssuance())
    }

    @Test
    fun interruptedSetupAndMovedPresetRequireAnExplicitDecision() {
        val first = WalletDemoProviderDescriptor("First", "https://provider.example", "org.first.provider")
        val moved = first.copy(servicePath = "org.second.provider")
        var secure: String? = null
        var stored: String? = null
        fun store(preset: WalletDemoProviderDescriptor?) = WalletDemoProviderPreferences(
            preset, { stored }, { stored = it }, { secure }, { secure = it },
        )
        store(first).stage(WalletDemoProviderChoice.Preset(first.id), "first-session")
        fun instruction(preset: WalletDemoProviderDescriptor) = WalletDisplayText.safeFailureMessage(
            assertFailsWith<IllegalStateException> { store(preset).providerForIssuance() },
        )
        assertEquals("Open the wallet app and complete Wallet Provider setup before using this wallet.", instruction(first))
        store(first).finishSetup()
        assertFailsWith<IllegalStateException> { store(null).providerForIssuance() }
        assertEquals("Open Settings → Wallet Provider to confirm the destination before receiving.", instruction(moved))
        store(moved).repair(WalletDemoProviderChoice.Preset(moved.id), "second-session")
        assertFailsWith<IllegalStateException> { store(moved).session(first) }
        assertEquals("second-session", store(moved).session(moved))
        secure = null
        assertEquals("Open Settings → Wallet Provider and enter a new session token.",
            assertFailsWith<WalletDemoProviderActionRequired> { store(moved).checkIssuanceSetup() }.instruction)
        stored = """{"type":"unknown"}"""
        assertFailsWith<IllegalStateException> { store(moved).providerForIssuance() }
        store(moved).repair(WalletDemoProviderChoice.None, "")
        assertNull(secure)
        assertNull(store(moved).providerForIssuance())
        store(moved).beginReset()
        assertEquals("Open the wallet app to finish resetting the wallet.", instruction(moved))
    }

    @Test
    fun issuanceReadsTheConfirmedDestinationAfterSetupAndDelegatesOtherIssuers() = runTest {
        val config = DemoWalletConfig(
            walletProviderDisplayName = "Demo Wallet Provider",
            walletProviderBaseUrl = "https://provider.example",
            walletProviderServicePath = "org.demo.wallet-provider",
        )
        var stored: String? = null
        var secure: String? = null
        fun preferences(deployment: DemoWalletConfig) = WalletDemoProviderPreferences(
            deployment.walletProviderPreset, { stored }, { stored = it }, { secure }, { secure = it },
        )
        val preferences = preferences(config)
        val issuance = config.issuanceConfiguration(preferences)
        val resolve = assertNotNull(issuance.walletProvider)
        assertFailsWith<IllegalStateException> { resolve() }
        assertEquals(KeyAttestationDecision.WalletProvider,
            assertNotNull(issuance.keyAttestation)("https://other.example"))

        val providerId = "https://provider.example/v2/org.demo.wallet-provider/wallet-provider-api"
        preferences.stage(WalletDemoProviderChoice.Preset(providerId), "preset-session")
        preferences.finishSetup()
        val configured = assertNotNull(resolve())
        assertEquals(config.walletProviderBaseUrl, configured.baseUrl)
        assertEquals(config.walletProviderServicePath, configured.servicePath)
        val renamed = config.copy(walletProviderDisplayName = "Renamed Provider")
        val renamedProvider = assertNotNull(renamed.issuanceConfiguration(preferences(renamed)).walletProvider?.invoke())
        assertEquals("preset-session", renamedProvider.bearerToken())
        val changed = config.copy(walletProviderBaseUrl = "https://other.example")
        assertFailsWith<IllegalStateException> { changed.issuanceConfiguration(preferences(changed)).walletProvider?.invoke() }

        preferences.stage(WalletDemoProviderChoice.None, "")
        preferences.finishSetup()
        assertEquals(WalletDemoProviderChoice.None, preferences.load())
        assertNull(resolve())
        assertFailsWith<IllegalStateException> { configured.bearerToken() }
    }

    @Test
    fun customProviderRestoresOnlyItsOwnSecureSession() = runTest {
        val config = DemoWalletConfig()
        val custom = WalletDemoProviderDescriptor("Custom Provider", "https://custom.example", "org.demo.wallet-provider")
        val choice = WalletDemoProviderChoice.Custom(custom)
        var stored: String? = null
        var secure: String? = null
        fun preferences() = WalletDemoProviderPreferences(
            null, { stored }, { stored = it }, { secure }, { secure = it },
        )
        preferences().stage(choice, "fixture-secret-marker")
        preferences().finishSetup()
        assertFalse(assertNotNull(stored).contains("fixture-secret-marker"))
        val reopened = preferences()
        assertEquals(custom, reopened.providerForIssuance())
        val sdkConfig = assertNotNull(config.issuanceConfiguration(reopened).walletProvider?.invoke())
        assertEquals("https://custom.example", sdkConfig.baseUrl)
        assertEquals("fixture-secret-marker", sdkConfig.bearerToken())
        assertFalse(sdkConfig.toString().contains("fixture-secret-marker"))
        assertFailsWith<IllegalArgumentException> { reopened.saveSession(custom, "invalid header\nvalue") }
        assertEquals("fixture-secret-marker", sdkConfig.bearerToken())
        reopened.saveSession(custom, "replacement-session")
        assertEquals("replacement-session", sdkConfig.bearerToken())
        val original = assertNotNull(secure)
        for (invalid in listOf(null, "broken-replacement-session", original.replace("replacement-session", ""),
            original.replace("custom.example", "other.example"))) {
            secure = invalid
            val failure = assertFailsWith<IllegalStateException> { sdkConfig.bearerToken() }
            assertFalse(failure.message.orEmpty().contains("replacement-session"))
        }
        reopened.saveSession(custom, "")
        assertNull(sdkConfig.bearerToken())

        reopened.beginReset()
        assertFailsWith<IllegalStateException> { sdkConfig.bearerToken() }
        reopened.finishReset {}
        assertNull(stored)
        assertNull(secure)
    }

    @Test
    fun providerOriginRejectsCredentialsAndUnencryptedRemoteEndpoints() {
        for (origin in listOf(
            "https://account:fixture-secret@provider.example",
            "https://provider.example?credential=fixture-secret",
            "https://provider.example/#fixture-secret",
            "https://provider.example/path",
            "http://provider.example",
            "provider.example",
        )) {
            val failure = assertFailsWith<IllegalArgumentException> {
                WalletDemoProviderDescriptor("Demo", origin, "org.demo.wallet-provider")
            }
            assertFalse(failure.message.orEmpty().contains("fixture-secret"))
        }
    }

    @Test
    fun demoAddressMatchesTheWalletLibraryConstant() {
        assertEquals(EnterpriseDemoWalletProvider.BASE_URL, DemoPublicBackendDefaults.walletProviderBaseUrl)
        assertEquals(EnterpriseDemoWalletProvider.SERVICE_PATH, DemoPublicBackendDefaults.walletProviderServicePath)
    }
}
