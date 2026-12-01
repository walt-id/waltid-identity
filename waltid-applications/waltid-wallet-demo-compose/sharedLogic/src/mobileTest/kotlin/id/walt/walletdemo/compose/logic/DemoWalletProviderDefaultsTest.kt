package id.walt.walletdemo.compose.logic

import id.walt.wallet2.walletprovider.EnterpriseDemoWalletProvider
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DemoWalletProviderDefaultsTest {
    @Test
    fun storedChoiceAppliesOnlyToTheSameProviderAndKeepsLegacyDefaults() = runTest {
        val config = DemoWalletConfig(
            walletProviderDisplayName = "Demo Wallet Provider",
            walletProviderBaseUrl = "https://provider.example",
            walletProviderServicePath = "org.demo.wallet-provider",
        )
        var stored: String? = null
        val sessions = mutableMapOf<String, String?>()
        fun preferences(deployment: DemoWalletConfig) = WalletDemoProviderPreferences(
            deployment.walletProviderPreset, { stored }, { stored = it }, sessions::get, { id, token -> sessions[id] = token },
        )
        val preferences = preferences(config)
        assertFailsWith<IllegalStateException> { preferences.loadForIssuance { false } }
        val legacyChoice = preferences.loadForIssuance { true }
        assertNull(config.toWalletProviderConnection(preferences, legacyChoice))
        assertNotNull(config.copy(walletProviderEnabled = true).toWalletProviderConnection(preferences, legacyChoice))

        val providerId = "https://provider.example/v2/org.demo.wallet-provider/wallet-provider-api"
        preferences.choose(WalletDemoProviderChoice.Preset(providerId), "preset-session")
        val choice = preferences.loadForIssuance { error("A confirmed choice does not consult the legacy PIN marker") }
        assertEquals(WalletDemoProviderChoice.Preset(providerId), choice)
        val renamed = config.copy(walletProviderDisplayName = "Renamed Provider")
        assertEquals("preset-session", renamed.toWalletProviderConnection(preferences(renamed), choice)?.bearerToken?.invoke())
        val changed = config.copy(walletProviderBaseUrl = "https://other.example", walletProviderEnabled = true)
        assertFailsWith<IllegalStateException> { changed.toWalletProviderConnection(preferences(changed), choice) }

        preferences.choose(WalletDemoProviderChoice.None, "")
        assertEquals(WalletDemoProviderChoice.None, preferences.load())
        assertNull(config.copy(walletProviderEnabled = true).toWalletProviderConnection(preferences, preferences.load()))
    }

    @Test
    fun customProviderRestoresOnlyItsOwnSecureSession() = runTest {
        val config = DemoWalletConfig(walletProviderEnabled = true, walletProviderBearerToken = "legacy-fixture-session")
        val custom = WalletDemoProviderDescriptor("Custom Provider", "https://custom.example", "org.demo.wallet-provider")
        val choice = WalletDemoProviderChoice.Custom(custom)
        var stored: String? = null
        val sessions = mutableMapOf<String, String?>()
        fun preferences() = WalletDemoProviderPreferences(
            null, { stored }, { stored = it }, sessions::get, { id, token -> sessions[id] = token },
        )
        preferences().choose(choice, "fixture-secret-marker")
        assertFalse(assertNotNull(stored).contains("fixture-secret-marker"))
        val reopened = preferences()
        assertEquals(choice, reopened.loadForIssuance { false })
        val sdkConfig = assertNotNull(config.toWalletProviderConnection(reopened, reopened.load()))
        assertEquals("https://custom.example", sdkConfig.config.baseUrl)
        assertEquals("fixture-secret-marker", sdkConfig.bearerToken())
        assertFalse(sdkConfig.toString().contains("fixture-secret-marker"))
        assertFailsWith<IllegalArgumentException> { reopened.saveSession(custom, "invalid header\nvalue") }
        assertEquals("fixture-secret-marker", sdkConfig.bearerToken())
        reopened.saveSession(custom, "replacement-session")
        assertEquals("replacement-session", sdkConfig.bearerToken())
        reopened.saveSession(custom, "")
        assertNull(sdkConfig.bearerToken())

        reopened.clear()
        assertNull(stored)
        assertNull(sessions[custom.id])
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
