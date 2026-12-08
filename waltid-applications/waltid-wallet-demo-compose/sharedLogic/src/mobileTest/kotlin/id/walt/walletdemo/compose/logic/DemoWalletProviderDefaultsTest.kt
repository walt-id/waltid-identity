package id.walt.walletdemo.compose.logic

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
        assertFailsWith<IllegalStateException> { preferences.loadForIssuance { true } }
        preferences.repair(WalletDemoProviderChoice.None, "")
        assertEquals(WalletDemoProviderChoice.None, preferences.loadForIssuance { true })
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
        assertFailsWith<IllegalStateException> { store().loadForIssuance { true } }
        store().stage(WalletDemoProviderChoice.None, "")
        store().finishSetup()
        assertEquals(WalletDemoProviderChoice.None, store().loadForIssuance { true })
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
        assertFailsWith<IllegalStateException> { store(first).loadForIssuance { true } }
        store(first).finishSetup()
        assertFailsWith<IllegalStateException> { store(null).loadForIssuance { true } }
        assertFailsWith<IllegalStateException> { store(moved).loadForIssuance { true } }
        store(moved).repair(WalletDemoProviderChoice.Preset(moved.id), "second-session")
        assertNull(store(moved).session(first))
        assertEquals("second-session", store(moved).session(moved))
        stored = """{"type":"unknown"}"""
        assertFailsWith<IllegalStateException> { store(moved).loadForIssuance { true } }
        store(moved).repair(WalletDemoProviderChoice.None, "")
        assertNull(secure)
        assertEquals(WalletDemoProviderChoice.None, store(moved).loadForIssuance { true })
    }

    @Test
    fun storedChoiceAppliesOnlyToTheSameProviderAndKeepsLegacyDefaults() = runTest {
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
        assertFailsWith<IllegalStateException> { preferences.loadForIssuance { false } }
        val legacyChoice = preferences.loadForIssuance { true }
        assertNull(config.toWalletProviderConnection(preferences, legacyChoice))
        val legacyConfig = config.copy(walletProviderEnabled = true)
        val legacyConnection = assertNotNull(legacyConfig.toWalletProviderConnection(preferences, legacyChoice))
        assertEquals(config.walletProviderBaseUrl, legacyConnection.config.baseUrl)
        assertEquals(config.walletProviderServicePath, legacyConnection.config.servicePath)
        for (incomplete in listOf(legacyConfig.copy(walletProviderBaseUrl = ""), legacyConfig.copy(walletProviderServicePath = " "))) {
            assertFailsWith<IllegalStateException> { incomplete.toWalletProviderConnection(preferences, legacyChoice) }
        }

        val providerId = "https://provider.example/v2/org.demo.wallet-provider/wallet-provider-api"
        preferences.stage(WalletDemoProviderChoice.Preset(providerId), "preset-session")
        preferences.finishSetup()
        val choice = preferences.loadForIssuance { error("A confirmed choice does not consult the legacy PIN marker") }
        assertEquals(WalletDemoProviderChoice.Preset(providerId), choice)
        val renamed = config.copy(walletProviderDisplayName = "Renamed Provider")
        assertEquals("preset-session", renamed.toWalletProviderConnection(preferences(renamed), choice)?.bearerToken?.invoke())
        val changed = config.copy(walletProviderBaseUrl = "https://other.example", walletProviderEnabled = true)
        assertFailsWith<IllegalStateException> { changed.toWalletProviderConnection(preferences(changed), choice) }

        preferences.stage(WalletDemoProviderChoice.None, "")
        preferences.finishSetup()
        assertEquals(WalletDemoProviderChoice.None, preferences.load())
        assertNull(config.copy(walletProviderEnabled = true).toWalletProviderConnection(preferences, preferences.loadForIssuance { true }))
    }

    @Test
    fun customProviderRestoresOnlyItsOwnSecureSession() = runTest {
        val config = DemoWalletConfig(walletProviderEnabled = true, walletProviderBearerToken = "legacy-fixture-session")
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
        assertEquals(choice, reopened.loadForIssuance { false })
        val sdkConfig = assertNotNull(config.toWalletProviderConnection(reopened, reopened.loadForIssuance { true }))
        assertEquals("https://custom.example", sdkConfig.config.baseUrl)
        assertEquals("fixture-secret-marker", sdkConfig.bearerToken())
        assertFalse(sdkConfig.toString().contains("fixture-secret-marker"))
        assertFailsWith<IllegalArgumentException> { reopened.saveSession(custom, "invalid header\nvalue") }
        assertEquals("fixture-secret-marker", sdkConfig.bearerToken())
        reopened.saveSession(custom, "replacement-session")
        assertEquals("replacement-session", sdkConfig.bearerToken())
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
